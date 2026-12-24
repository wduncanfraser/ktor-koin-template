package com.example.core.authorization

import dev.openfga.sdk.api.model.AuthorizationModel

/**
 * A relation through which other resources point at a resource: tuples `<objectType>:<x>#<relation>@<type>:<id>`, or
 * `...@<type>:<id>#<userRelation>` when the model relates a userset (e.g. `[team#member]`). This template's only one
 * is a todo's `parent_list`, pointing at its `todo_list`.
 */
data class ChildLink(val objectType: String, val relation: String, val userRelation: String? = null) {
    /** The Read filter's user for [fgaObject] (`type:id`), the resource the links point at. */
    fun user(fgaObject: String): String = userRelation?.let { "$fgaObject#$it" } ?: fgaObject
}

/**
 * The [ChildLink]s of each type in [model], keyed by the type they point at: for every relation, each type it may
 * relate directly (its `directly_related_user_types`), except wildcards (`type:*`), which name no resource. So the
 * model is the only place links are declared, and a new one is cleaned up without code changes.
 */
fun childLinks(model: AuthorizationModel): Map<String, List<ChildLink>> =
    model.typeDefinitions
        .flatMap { definition ->
            definition.metadata?.relations.orEmpty().flatMap { [relation, metadata] ->
                metadata.directlyRelatedUserTypes.orEmpty()
                    .filter { it.wildcard == null }
                    .map { it.type to ChildLink(definition.type, relation, it.relation?.takeIf(String::isNotBlank)) }
            }
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { [_, links] -> links.distinct() }
