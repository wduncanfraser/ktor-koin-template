package com.example.core.domain

/**
 * Model data and metadata that describes the current page of items.
 */
data class Page<T>(
    val data: List<T>,
    val pageNumber: Long,
    val pageSize: Int,
    val totalRows: Long,
    val totalPages: Long,
)
