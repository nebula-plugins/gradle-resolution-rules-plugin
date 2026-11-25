/*
 * Copyright 2016 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */
package nebula.plugin.resolutionrules

import com.netflix.nebula.interop.VersionWithSelector
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.artifacts.CacheableRule
import org.gradle.api.artifacts.ComponentMetadataContext
import org.gradle.api.artifacts.ComponentMetadataDetails
import org.gradle.api.artifacts.ComponentMetadataRule
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.DependencySubstitution
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ModuleIdentifier
import org.gradle.api.artifacts.ModuleVersionIdentifier
import org.gradle.api.artifacts.ResolutionStrategy
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.internal.ReusableAction
import org.gradle.api.internal.artifacts.DefaultModuleIdentifier
import org.gradle.api.internal.artifacts.DefaultModuleVersionIdentifier
import org.gradle.api.internal.artifacts.ivyservice.dependencysubstitution.DefaultDependencySubstitutions
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.ExactVersionSelector
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.strategy.VersionSelector
import java.io.Serializable
import javax.inject.Inject

interface Rule : Serializable {
    fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    )
}

interface BasicRule : Rule {
    var ruleSet: String?
    val reason: String
    val author: String
    val date: String
}

interface ModuleRule : BasicRule {
    val module: String
}

data class RuleSet(
    val replace: List<ReplaceRule> = emptyList(),
    val substitute: List<SubstituteRule> = emptyList(),
    val reject: List<RejectRule> = emptyList(),
    val deny: List<DenyRule> = emptyList(),
    val exclude: List<ExcludeRule> = emptyList(),
    val align: List<AlignRule> = emptyList()
) : Serializable {

    lateinit var name: String

    /**
     * Creates the ordered first-pass registrations, including wrappers that hold substitution and rejection indexes.
     * [NebulaResolutionRulesService.PreparedRules] retains this result for reuse across a project's configurations,
     * keeping derived runtime caches out of this serializable rule model.
     */
    fun dependencyRulesPartOne(): List<Rule> =
        replace + listOf(DenyRules(deny)) + exclude + listOf(SubstituteRules(substitute), RejectRules(reject))

    /** Copies the alignment rules for the prepared selection's second registration pass. */
    fun dependencyRulesPartTwo(): List<AlignRule> = align.toList()

    fun generateAlignmentBelongsToName() {
        align.forEachIndexed { index, alignRule ->
            var abbreviatedAlignGroup = alignRule.group.toString()
                .replace("|", "-or-")

            val onlyAlphabeticalRegex = Regex("[^A-Za-z.\\-]")
            abbreviatedAlignGroup = onlyAlphabeticalRegex.replace(abbreviatedAlignGroup, "")

            alignRule.belongsToName = "$name-$index-for-$abbreviatedAlignGroup"
        }
    }
}

fun RuleSet.withName(ruleSetName: String): RuleSet {
    name = ruleSetName
    listOf(replace, substitute, reject, deny, exclude, align).flatten().forEach { it.ruleSet = ruleSetName }
    generateAlignmentBelongsToName()
    return this
}

fun Collection<RuleSet>.flatten() = RuleSet(
    flatMap { it.replace },
    flatMap { it.substitute },
    flatMap { it.reject },
    flatMap { it.deny },
    flatMap { it.exclude },
    flatMap { it.align })

data class ReplaceRule(
    override val module: String,
    val with: String,
    override var ruleSet: String?,
    override val reason: String,
    override val author: String,
    override val date: String
) : ModuleRule, Serializable {
    private val withId = with.toModuleId()

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        if (configuration.name == "compileClasspath") { // Apply only once per project. This is one way to ensure it'll be run for only one configuration
            project.dependencies.components.all(CapabilityMetadataRule::class.java) {
                it.params(this)
            }
        }

        configuration.resolutionStrategy.capabilitiesResolution.withCapability("${ruleSet}-capability:${ruleSet}-capability") { capabilityResolutionDetails ->
            val toBeSelected = capabilityResolutionDetails.candidates.find {
                it.id is ModuleComponentIdentifier &&
                        (it.id as ModuleComponentIdentifier).moduleIdentifier == withId
            }
            if (toBeSelected != null) {
                capabilityResolutionDetails.select(toBeSelected)
                capabilityResolutionDetails.because("replaced $module -> $with because '$reason' by rule $ruleSet")
            }
        }
    }
}

@CacheableRule
open class CapabilityMetadataRule @Inject constructor(val rule: ReplaceRule) : ComponentMetadataRule, Serializable,
    ReusableAction {
    private val logger: Logger = Logging.getLogger(CapabilityMetadataRule::class.java)
    private val moduleId = rule.module.toModuleId()
    private val withId = rule.with.toModuleId()

    override fun execute(componentMetadataContext: ComponentMetadataContext?) {
        modifyDetails(componentMetadataContext!!.details)
    }

    private fun modifyDetails(details: ComponentMetadataDetails) {
        val moduleIdMatches = moduleId.group == details.id.group && moduleId.name == details.id.name
        val withIdMatches = withId.group == details.id.group && withId.name == details.id.name
        if (moduleIdMatches || withIdMatches) {
            details.allVariants { variantMetadata ->
                variantMetadata.withCapabilities { mutableCapabilitiesMetadata ->
                    mutableCapabilitiesMetadata.addCapability(
                        "${rule.ruleSet}-capability",
                        "${rule.ruleSet}-capability",
                        details.id.version
                    )
                }
            }
            logger.debug("Adding capability based on '${details.id.group}:${details.id.name}:${details.id.version}' from replacement rule '${rule.ruleSet}'")
        }
    }
}

data class SubstituteRule(
    val module: String, val with: String, override var ruleSet: String?,
    override val reason: String, override val author: String, override val date: String
) : BasicRule, Serializable {
    @Transient lateinit var substitutedVersionId: ModuleVersionIdentifier
    @Transient lateinit var withComponentSelector: ModuleComponentSelector
    @Transient lateinit var versionSelector: VersionSelector

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        throw UnsupportedOperationException("Substitution rules cannot be applied directly and must be applied via SubstituteRules")
    }

    fun isInitialized(): Boolean = this::substitutedVersionId.isInitialized

    fun acceptsVersion(version: String): Boolean {
        if (substitutedVersionId.version.isNotEmpty() && version.isEmpty()) {
            return false
        }
        return if (substitutedVersionId.version.isNotEmpty()) {
            when (VersionWithSelector(version).asSelector()) {
                is ExactVersionSelector -> versionSelector.accept(version)
                else -> false
            }
        } else true
    }
}

class SubstituteRules(val rules: List<SubstituteRule>) : Rule {
    companion object {
        private val SUBSTITUTIONS_ADD_RULE = try {
            DefaultDependencySubstitutions::class.java.getDeclaredMethod(
                "addSubstitution",
                Action::class.java,
                Boolean::class.java
            ).apply { isAccessible = true }
        } catch (e: NoSuchMethodException) {
            // Method not available in this Gradle version - will fall back to public API
            null
        }
    }

    @Transient private lateinit var rulesById: Map<ModuleIdentifier, List<SubstituteRule>>

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        if (!this::rulesById.isInitialized) {
            val substitution = resolutionStrategy.dependencySubstitution
            rulesById = rules.map { rule ->
                if (!rule.isInitialized()) {
                    rule.substitutedVersionId = rule.module.toModuleVersionId()
                    val withModule = substitution.module(rule.with)
                    if (withModule !is ModuleComponentSelector) {
                        throw SubstituteRuleMissingVersionException(rule.with, rule)
                    }
                    rule.withComponentSelector = withModule
                    rule.versionSelector = VersionWithSelector(rule.substitutedVersionId.version).asSelector()
                }
                rule
            }.groupBy { it.substitutedVersionId.module }
                .mapValues { entry -> entry.value.sortedBy { it.substitutedVersionId.version } }
        }

        val substitutionAction = Action<DependencySubstitution> { details ->
            val requested = details.requested
            if (requested is ModuleComponentSelector) {
                val rules = rulesById[requested.moduleIdentifier] ?: return@Action
                rules.forEach { rule ->
                    val withComponentSelector = rule.withComponentSelector
                    if (rule.acceptsVersion(requested.version)) {
                        val message =
                            "substituted ${rule.substitutedVersionId} with $withComponentSelector because '${rule.reason}' by rule ${rule.ruleSet}"
                        details.useTarget(
                            withComponentSelector,
                            message
                        )
                        return@Action
                    }
                }
            }
        }

        /*
         * Unfortunately impossible to avoid an internal/protected method dependency for now:
         *
         * - We can't dependencySubstitutions.all because it causes the configuration to be resolved at task graph calculation time due to the possibility of project substitutions there
         * - Likewise eachDependency has it's own performance issues - https://github.com/gradle/gradle/issues/16151
         *
         * There's no alternative to all that only allows module substitution and we only ever substitute modules for modules, so this is completely safe.
         */
        if (SUBSTITUTIONS_ADD_RULE != null) {
            try {
                SUBSTITUTIONS_ADD_RULE.invoke(resolutionStrategy.dependencySubstitution, substitutionAction, false)
            } catch (e: Exception) {
                // Fall back to public API if reflection fails
                resolutionStrategy.dependencySubstitution.all(substitutionAction)
            }
        } else {
            // Use public API for newer Gradle versions
            resolutionStrategy.dependencySubstitution.all(substitutionAction)
        }
    }
}

data class RejectRule(
    override val module: String,
    override var ruleSet: String?,
    override val reason: String,
    override val author: String,
    override val date: String
) : ModuleRule {
    val moduleVersionId = module.toModuleVersionId()
    @Transient lateinit var versionSelector: VersionSelector

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        throw UnsupportedOperationException("Reject rules cannot be applied directly and must be applied via RejectRules")
    }

    fun hasVersionSelector(): Boolean = this::versionSelector.isInitialized
}

data class RejectRules(val rules: List<RejectRule>) : Rule {
    private val ruleByModuleIdentifier = rules.groupBy { it.moduleVersionId.module }

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        resolutionStrategy.componentSelection.all { selection ->
            val candidate = selection.candidate
            val rules = ruleByModuleIdentifier[candidate.moduleIdentifier] ?: return@all
            rules.forEach { rule ->
                rule.versionSelector = VersionWithSelector(rule.moduleVersionId.version).asSelector()
                if (!rule.hasVersionSelector() || rule.versionSelector.accept(candidate.version)) {
                    val message = "rejected by rule ${rule.ruleSet} because '${rule.reason}'"
                    selection.reject(message)
                    if (!rule.hasVersionSelector()) {
                        return@forEach
                    }
                }
            }
        }
    }
}

data class DenyRule(
    override val module: String,
    override var ruleSet: String?,
    override val reason: String,
    override val author: String,
    override val date: String
) : ModuleRule {
    private val moduleVersionId = module.toModuleVersionId()

    internal val moduleId: ModuleIdentifier
        get() = moduleVersionId.module

    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        val match = configuration.allDependencies.find {
            it is ExternalModuleDependency && it.group == moduleId.group && it.name == moduleId.name
        }
        applyToMatch(match, resolutionStrategy)
    }

    /**
     * Applies this rule given the first external dependency of the configuration on [moduleId], or null if there is none.
     */
    internal fun applyToMatch(match: Dependency?, resolutionStrategy: ResolutionStrategy) {
        if (match != null && (moduleVersionId.version.isEmpty() || match.version == moduleVersionId.version)) {
            resolutionStrategy.componentSelection.withModule(moduleId) { selection ->
                val message = "denied by rule $ruleSet because '$reason'"
                selection.reject(message)
            }
            throw DependencyDeniedException(moduleVersionId, this)
        }
    }
}

/**
 * Applies deny rules in order, as [DenyRule.apply] would, but walks the dependencies of the configuration once rather
 * than once per rule.
 */
class DenyRules(val rules: List<DenyRule>) : Rule {
    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        if (rules.isEmpty()) {
            return
        }
        // Keep the first dependency on each module, which is the one DenyRule.apply finds.
        val firstDependencyByModule = HashMap<ModuleIdentifier, Dependency>()
        configuration.allDependencies.forEach { dependency ->
            val group = dependency.group
            if (dependency is ExternalModuleDependency && group != null) {
                firstDependencyByModule.putIfAbsent(DefaultModuleIdentifier.newId(group, dependency.name), dependency)
            }
        }
        rules.forEach { rule -> rule.applyToMatch(firstDependencyByModule[rule.moduleId], resolutionStrategy) }
    }
}

data class ExcludeRule(
    override val module: String,
    override var ruleSet: String?,
    override val reason: String,
    override val author: String,
    override val date: String
) : ModuleRule {
    private val moduleId = module.toModuleId()

    @Override
    override fun apply(
        project: Project,
        configuration: Configuration,
        resolutionStrategy: ResolutionStrategy,
        extension: NebulaResolutionRulesExtension
    ) {
        val message =
            "excluded $moduleId and transitive dependencies for all dependencies of this configuration by rule $ruleSet"
        ResolutionRulesPlugin.Logger.debug(message)
        // TODO: would like a core Gradle feature that accepts a reason
        configuration.exclude(moduleId.group, moduleId.name)
        resolutionStrategy.componentSelection.withModule(moduleId.toString()) { selection ->
            selection.reject(message)
        }
    }
}

class DependencyDeniedException(moduleVersionId: ModuleVersionIdentifier, rule: DenyRule) :
    Exception("Dependency $moduleVersionId denied by rule ${rule.ruleSet}")

class SubstituteRuleMissingVersionException(moduleId: String, rule: SubstituteRule) :
    Exception("The dependency to be substituted ($moduleId) must have a version. Rule ${rule.ruleSet} is invalid")

fun Configuration.exclude(group: String, module: String) {
    exclude(mapOf("group" to group, "module" to module))
}

fun String.toModuleId(): ModuleIdentifier {
    val parts = split(":")
    check(parts.size == 2) { "$this is an invalid module identifier" }
    return DefaultModuleIdentifier.newId(parts[0], parts[1])
}

fun String.toModuleVersionId(): ModuleVersionIdentifier {
    val parts = split(":")
    val id = DefaultModuleIdentifier.newId(parts[0], parts[1])
    check((2..3).contains(parts.size)) { "$this is an invalid module identifier" }
    return DefaultModuleVersionIdentifier.newId(id, if (parts.size == 3) parts[2] else "")
}
