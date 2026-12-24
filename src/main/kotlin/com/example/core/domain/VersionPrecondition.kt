package com.example.core.domain

/**
 * What a conditional change requires of a resource's version, checked after the resource is read under lock and
 * before anything is written. A change without one applies whatever the version.
 */
sealed interface VersionPrecondition {
    fun isMetBy(version: Long): Boolean

    /** Any version, so only that the resource exists. */
    data object AnyVersion : VersionPrecondition {
        override fun isMetBy(version: Long) = true
    }

    /** One of [versions]. Empty when nothing the client sent can match, so it's never met. */
    data class OneOf(val versions: Set<Long>) : VersionPrecondition {
        override fun isMetBy(version: Long) = version in versions
    }
}
