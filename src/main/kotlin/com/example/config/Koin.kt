package com.example.config

import com.example.authn.authNModule
import com.example.todo.todoModule
import com.example.todolist.todoListModule
import io.ktor.server.application.Application
import io.ktor.server.application.install
import org.koin.ktor.plugin.Koin
import org.koin.logger.slf4jLogger

fun Application.configureKoin() {
    install(Koin) {
        slf4jLogger()
        modules(
            tracingModule,
            monitoringModule,
            httpClientModule,
            authNModule,
            databaseModule(),
            redisModule(),
            openFgaModule(),
            jobsModule(),
            idempotencyModule(),
            todoModule,
            todoListModule,
        )
    }
}
