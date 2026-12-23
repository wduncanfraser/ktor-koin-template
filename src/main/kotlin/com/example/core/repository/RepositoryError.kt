package com.example.core.repository

/**
 * All error conditions that can happen in a repository query
 */
sealed interface RepositoryError {
    /** The exception behind the error, or null when there's none (a record not found). */
    val cause: Throwable?

    /**
     * Error type used when a specified record is not found in a direct query
     */
    data object RecordNotFound : RepositoryError {
        override val cause: Throwable? = null
    }

    /**
     * Error for when a record violates a database constraint
     */
    data class RecordConstraintViolation(override val cause: Throwable) : RepositoryError

    /**
     * Error type used when a lock wait timeout is exceeded
     */
    data class LockTimeout(override val cause: Throwable) : RepositoryError

    /**
     * Error type used when an unexpected exception is thrown
     */
    data class UnhandledException(override val cause: Throwable) : RepositoryError
}
