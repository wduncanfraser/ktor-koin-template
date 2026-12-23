package com.example.config

import com.sksamuel.cohort.HealthStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.r2dbc.spi.ConnectionFactories
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import kotlin.time.Duration.Companion.seconds

class PostgresHealthCheckTest : FunSpec({
    test("is unhealthy while Postgres doesn't answer") {
        // Nothing listens on port 1.
        val factory = ConnectionFactories.get("r2dbc:postgresql://todo:todo@127.0.0.1:1/todo?connectTimeout=PT1S")
        val check = PostgresHealthCheck(DSL.using(factory, SQLDialect.POSTGRES), timeout = 2.seconds)

        check.check().status shouldBe HealthStatus.Unhealthy
    }
})
