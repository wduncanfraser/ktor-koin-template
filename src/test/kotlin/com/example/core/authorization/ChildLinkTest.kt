package com.example.core.authorization

import dev.openfga.sdk.api.model.AuthorizationModel
import dev.openfga.sdk.api.model.Metadata
import dev.openfga.sdk.api.model.RelationMetadata
import dev.openfga.sdk.api.model.RelationReference
import dev.openfga.sdk.api.model.TypeDefinition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private fun ref(type: String, relation: String? = null, wildcard: Boolean = false) = RelationReference()
    .type(type)
    .relation(relation)
    .wildcard(if (wildcard) emptyMap<String, Any>() else null)

private fun type(name: String, vararg relations: Pair<String, List<RelationReference>>) = TypeDefinition()
    .type(name)
    .metadata(
        if (relations.isEmpty()) {
            null
        } else {
            Metadata().relations(
                relations.associate { (relation, refs) ->
                    relation to RelationMetadata().directlyRelatedUserTypes(refs)
                },
            )
        },
    )

// This template's model, plus a self-referencing folder and a doc shared with users, everyone and team members.
private val model = AuthorizationModel().typeDefinitions(
    listOf(
        type("user"),
        type("team", "member" to listOf(ref("user"))),
        type("todo_list", "owner" to listOf(ref("user")), "viewer" to listOf(ref("user"))),
        type("todo", "parent_list" to listOf(ref("todo_list"))),
        type("folder", "parent" to listOf(ref("folder"))),
        type("doc", "viewer" to listOf(ref("user"), ref("user", wildcard = true), ref("team", "member"))),
    ),
)

class ChildLinkTest : FunSpec({
    val links = childLinks(model)

    test("a list's links are its todos' parent_list") {
        links["todo_list"] shouldBe listOf(ChildLink("todo", "parent_list"))
    }

    test("nothing points at a todo") {
        links["todo"] shouldBe null
    }

    test("a self-referencing relation links a type to itself") {
        links["folder"] shouldBe listOf(ChildLink("folder", "parent"))
    }

    test("a userset reference reads the resource's userset") {
        links["team"] shouldBe listOf(ChildLink("doc", "viewer", "member"))
        ChildLink("doc", "viewer", "member").user("team:t1") shouldBe "team:t1#member"
        ChildLink("todo", "parent_list").user("todo_list:l1") shouldBe "todo_list:l1"
    }

    test("a wildcard names no resource") {
        links.getValue("user").filter { it.objectType == "doc" } shouldBe listOf(ChildLink("doc", "viewer"))
    }
})
