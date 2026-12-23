package com.example.core.idempotency

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class IdempotencyKeyTest : FunSpec({
    test("the fingerprint is the hex SHA-256 of the method, path and body") {
        IdempotencyKey.fingerprint("POST", "/api/v1/todo-lists", """{"name":"Groceries"}""".toByteArray()) shouldBe
            "2cc696d6f2806d308e48e21842afcdfbac5cd80338b5484bc7e5b8aaaf9a959a"
    }

    test("the same body re-encoded is a different request") {
        IdempotencyKey.fingerprint("POST", "/api/v1/todo-lists", """{"name": "Groceries"}""".toByteArray()) shouldNotBe
            IdempotencyKey.fingerprint("POST", "/api/v1/todo-lists", """{"name":"Groceries"}""".toByteArray())
    }
})
