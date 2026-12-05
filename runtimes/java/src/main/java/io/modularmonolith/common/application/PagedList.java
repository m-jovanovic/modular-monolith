package io.modularmonolith.common.application;

import java.util.List;

public record PagedList<T>(
        List<T> items,
        int page,
        int pageSize,
        int totalCount,
        boolean hasNextPage,
        boolean hasPreviousPage) {

    public static <T> PagedList<T> of(List<T> items, int page, int pageSize, int totalCount) {
        return new PagedList<>(
                List.copyOf(items),
                page,
                pageSize,
                totalCount,
                (long) page * pageSize < totalCount,
                page > 1);
    }
}
