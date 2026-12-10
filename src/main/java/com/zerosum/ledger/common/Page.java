package com.zerosum.ledger.common;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a keyset-paginated list, newest first: {@code {items, nextCursor}}. Pass {@code nextCursor}
 * back as {@code ?cursor=} for the next page; it is null on the last page.
 *
 * <p>{@code <T, C>} are type parameters (Java generics): T is the item type, C the cursor type (an id for
 * most lists, a date for reconciliations), so one record serves every list.
 */
public record Page<T, C>(List<T> items, C nextCursor) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    /**
     * Builds a page from rows read with {@code LIMIT limit + 1}: if the extra row exists there is another
     * page, and the cursor is the key of the last row returned.
     */
    public static <T, C> Page<T, C> of(List<T> rows, int limit, Function<T, C> keyOf) {
        if (rows.size() <= limit) {
            return new Page<>(rows, null);
        }
        List<T> page = List.copyOf(rows.subList(0, limit));
        return new Page<>(page, keyOf.apply(page.getLast()));
    }

    public static void requireValidLimit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("limit must be between 1 and " + MAX_LIMIT);
        }
    }

    public static void requireValidIdCursor(Long cursor) {
        if (cursor != null && cursor < 1) {
            throw new BadRequestException("cursor must be a positive id");
        }
    }
}
