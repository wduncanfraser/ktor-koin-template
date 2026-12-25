package com.example.core.api

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CanonicalUuidTest : FunSpec({
    val id = UUID.fromString("0a1b2c3d-0e0f-4a1b-8c2d-0e0f0a1b2c3d")

    test("takes the canonical hyphenated form, in either case") {
        parseCanonicalUuid("0a1b2c3d-0e0f-4a1b-8c2d-0e0f0a1b2c3d") shouldBe id
        parseCanonicalUuid("0A1B2C3D-0E0F-4A1B-8C2D-0E0F0A1B2C3D") shouldBe id
    }

    test("refuses the short groups UUID.fromString takes, so each id has one form") {
        UUID.fromString("a1b2c3d-e0f-4a1b-8c2d-e0f0a1b2c3d") shouldBe id
        parseCanonicalUuid("a1b2c3d-e0f-4a1b-8c2d-e0f0a1b2c3d") shouldBe null
        parseCanonicalUuid("1-1-1-1-1") shouldBe null
    }

    test("refuses the unhyphenated, braced and URN forms, and anything else") {
        listOf(
            "0a1b2c3d0e0f4a1b8c2d0e0f0a1b2c3d",
            "{0a1b2c3d-0e0f-4a1b-8c2d-0e0f0a1b2c3d}",
            "urn:uuid:0a1b2c3d-0e0f-4a1b-8c2d-0e0f0a1b2c3d",
            "0a1b2c3d-0e0f-4a1b-8c2d-0e0f0a1b2c3g",
            "",
        ).forEach { parseCanonicalUuid(it) shouldBe null }
    }
})
