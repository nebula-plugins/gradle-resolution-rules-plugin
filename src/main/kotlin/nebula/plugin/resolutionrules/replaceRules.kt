package nebula.plugin.resolutionrules

import org.codehaus.groovy.runtime.InvokerHelper
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.artifacts.ComponentMetadataContext
import org.gradle.api.artifacts.ComponentMetadataRule
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ResolutionStrategy
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.maven.PomModuleDescriptor
import org.gradle.internal.component.external.model.maven.MavenModuleResolveMetadata
import java.util.Base64
import javax.inject.Inject

private const val REPLACEMENT_CAPABILITY_GROUP = "nebula.replacement"

private fun ReplaceRule.capabilityName(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString("$module->$with".toByteArray(Charsets.UTF_8))

/**
 * Gradle's `replacedBy` keeps one target per source: registering another target overwrites the first.
 * Sources with multiple targets, together with their related replacement rules, use capabilities instead.
 * Unrelated rules continue to use `replacedBy`.
 */
class ReplaceRules(rules: List<ReplaceRule>) : Rule {
    val replacedByRules: List<ReplaceRule>
    private val capabilityRules: List<ReplaceRule>
    @Transient private var metadataRegistered = false

    val requiresCapabilities: Boolean
        get() = capabilityRules.isNotEmpty()

    init {
        val targets = rules.groupBy { it.module }.mapValues { (_, rules) -> rules.map { it.with }.toSet() }
        // Include incoming and outgoing rules so a chain is not split between replacedBy and capability resolution.
        val related = rules.flatMap { listOf(it.module to it.with, it.with to it.module) }
            .groupBy({ it.first }, { it.second })
        val affected = mutableSetOf<String>()
        val pending = ArrayDeque(targets.filterValues { it.size > 1 }.keys)
        while (pending.isNotEmpty()) {
            val module = pending.removeFirst()
            if (affected.add(module)) pending.addAll(related[module].orEmpty())
        }
        replacedByRules = rules.filterNot { it.module in affected }
        capabilityRules = rules.filter { it.module in affected }.distinctBy { it.module to it.with }

        val visited = mutableSetOf<String>()
        val visiting = linkedSetOf<String>()
        fun visit(module: String) {
            if (module in visited) return
            if (!visiting.add(module)) {
                throw InvalidUserDataException("Replacement rules contain a cycle: ${(visiting.toList() + module).joinToString(" -> ")}")
            }
            targets[module].orEmpty().forEach(::visit)
            visiting.remove(module)
            visited.add(module)
        }
        affected.forEach(::visit)
    }

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        if (!metadataRegistered) {
            val capabilitiesByModule = capabilityRules.flatMap { rule ->
                val capability = rule.capabilityName()
                listOf(rule.module to capability, rule.with to capability)
            }.groupBy({ it.first }, { it.second })
            capabilitiesByModule.forEach { (module, capabilities) ->
                project.dependencies.components.withModule(module, ReplacementCapabilityMetadataRule::class.java) {
                    it.params(capabilities)
                }
            }
            metadataRegistered = true
        }
        capabilityRules.forEach { rule ->
            val target = rule.with.toModuleId()
            // Each relationship gets its own capability: two targets of the same source need not conflict.
            resolutionStrategy.capabilitiesResolution.withCapability(
                REPLACEMENT_CAPABILITY_GROUP, rule.capabilityName()
            ) { details ->
                val winner = details.candidates.find { candidate ->
                    val id = candidate.id
                    id is ModuleComponentIdentifier && id.group == target.group && id.module == target.name
                }
                if (winner != null) {
                    details.select(winner).because(
                        "replaced ${rule.module} -> ${rule.with} because '${rule.reason}' by rule ${rule.ruleSet}"
                    )
                }
            }
        }
    }
}

// Gradle's cacheable-rule path drops capability changes from realised legacy Maven configurations.
abstract class ReplacementCapabilityMetadataRule @Inject constructor(private val capabilities: List<String>) : ComponentMetadataRule {
    override fun execute(context: ComponentMetadataContext) {
        if (context.getDescriptor(PomModuleDescriptor::class.java)?.packaging == "pom") {
            // Gradle retains context.metadata for POM metadata missing from the public descriptor:
            // https://github.com/gradle/gradle/issues/12349
            val metadata = InvokerHelper.getProperty(context, "metadata") as MavenModuleResolveMetadata
            // A relocation must not compete with the component it forwards to.
            if (metadata.isRelocated) return
        }
        context.details.allVariants { variant ->
            variant.withCapabilities { metadata ->
                capabilities.forEach { metadata.addCapability(REPLACEMENT_CAPABILITY_GROUP, it, "1") }
            }
        }
    }
}
