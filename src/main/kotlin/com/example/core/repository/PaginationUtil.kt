package com.example.core.repository

import com.example.core.domain.Page

object PaginationUtil {
    fun calculateTotalPages(totalRows: Long, pageSize: Int): Long = (totalRows + pageSize - 1) / pageSize

    /** Only for a page that isn't past the last, so it's at most the row count. */
    fun calculateOffset(page: Long, pageSize: Int): Long = (page - 1) * pageSize

    /**
     * A [Page] with no rows — for callers already known in advance to have access to nothing.
     */
    fun <T> emptyPage(pageSize: Int, page: Long): Page<T> =
        Page(data = emptyList(), pageNumber = page, pageSize = pageSize, totalRows = 0, totalPages = 0)
}
