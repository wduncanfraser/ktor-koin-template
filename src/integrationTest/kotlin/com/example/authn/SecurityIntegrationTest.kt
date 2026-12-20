package com.example.authn

import com.example.IntegrationTestBase
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID

class SecurityIntegrationTest : IntegrationTestBase({
    context("GET /sessions") {
        test("lists the caller's sessions without OAuth tokens") {
            // Valkey isn't flushed between tests, so use a user no other test signs in as.
            val userId = "sessions-user-${UUID.randomUUID()}"
            val client = createAuthenticatedTestClient(defaultTestSession().copy(userId = userId))

            val response = client.get("/sessions")

            response.status shouldBe HttpStatusCode.OK
            val body = response.bodyAsText()
            body shouldNotContain "accessToken"
            body shouldNotContain "refreshToken"
            body shouldNotContain "test-access-token"
            val sessions = Json.parseToJsonElement(body).jsonArray
            sessions.size shouldBe 1
            sessions.single().jsonObject.keys shouldBe setOf("userId", "expiration")
            body shouldContain userId
        }
    }
})
