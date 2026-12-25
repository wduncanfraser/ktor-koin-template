package com.example.core.api

import com.example.core.domain.VersionPrecondition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class EntityTagsTest : FunSpec({
    test("an ETag is the version in double quotes") {
        EntityTags.of(3) shouldBe "\"3\""
    }

    test("no header is no precondition") {
        EntityTags.parseIfMatch(null) shouldBe null
    }

    test("* is any version") {
        EntityTags.parseIfMatch("*") shouldBe VersionPrecondition.AnyVersion
        VersionPrecondition.AnyVersion.isMetBy(42) shouldBe true
    }

    test("a list of tags is any of their versions, whatever the spacing") {
        val precondition = EntityTags.parseIfMatch(""" "1" ,"3",  "7"""")
        precondition shouldBe VersionPrecondition.OneOf(setOf(1, 3, 7))
        precondition?.isMetBy(3) shouldBe true
        precondition?.isMetBy(2) shouldBe false
    }

    test("comparison is strong, so a weak tag never matches") {
        EntityTags.parseIfMatch("W/\"3\"") shouldBe VersionPrecondition.OneOf(emptySet())
        EntityTags.parseIfMatch("""W/"3", "4"""") shouldBe VersionPrecondition.OneOf(setOf(4))
    }

    test("a tag that isn't a version never matches") {
        val precondition = EntityTags.parseIfMatch("\"abc\"")
        precondition shouldBe VersionPrecondition.OneOf(emptySet())
        precondition?.isMetBy(1) shouldBe false
    }

    test("comparison is of the whole tag, so another spelling of the version never matches") {
        val precondition = EntityTags.parseIfMatch(""""01", "+1", "-0"""")
        precondition shouldBe VersionPrecondition.OneOf(emptySet())
    }
})
