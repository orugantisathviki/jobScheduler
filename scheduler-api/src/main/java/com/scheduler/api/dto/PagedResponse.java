package com.scheduler.api.dto;

import java.util.List;

/**
 * Paginated collection envelope with authoritative total counts and page bounds.
 */
public record PagedResponse<T>(
        List<T> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean first,
        boolean last
) {
}
