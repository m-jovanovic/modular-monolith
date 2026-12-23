package io.modularmonolith.common.database

import kotlinx.serialization.Serializable

@ConsistentCopyVisibility
data class Paging private constructor(val page: Int, val pageSize: Int) {
    val offset: Long get() = (page - 1L) * pageSize

    companion object {
        private const val DEFAULT_PAGE_SIZE = 25
        private const val MAX_PAGE_SIZE = 100

        fun of(page: Int?, pageSize: Int?) =
            Paging((page ?: 1).coerceAtLeast(1), (pageSize ?: DEFAULT_PAGE_SIZE).coerceIn(1, MAX_PAGE_SIZE))
    }
}

/** One page of a list; [totalCount] counts every row that matches the filters. */
@Serializable
data class PagedList<T>(
    val items: List<T>,
    val page: Int,
    val pageSize: Int,
    val totalCount: Int,
    val hasNextPage: Boolean,
    val hasPreviousPage: Boolean,
) {
    constructor(items: List<T>, paging: Paging, totalCount: Int) : this(
        items = items,
        page = paging.page,
        pageSize = paging.pageSize,
        totalCount = totalCount,
        hasNextPage = paging.page.toLong() * paging.pageSize < totalCount,
        hasPreviousPage = paging.page > 1,
    )
}
