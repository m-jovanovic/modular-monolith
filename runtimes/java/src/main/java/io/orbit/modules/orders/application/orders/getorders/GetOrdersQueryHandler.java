package io.orbit.modules.orders.application.orders.getorders;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.application.PagedList;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.application.abstractions.IOrdersReadQueries;
import io.orbit.modules.orders.application.abstractions.OrderRow;
import io.orbit.modules.orders.application.orders.getorderbyid.OrderResponse;
import java.util.List;

public final class GetOrdersQueryHandler implements IQueryHandler<GetOrdersQuery, PagedList<OrderResponse>> {
    private final IOrdersReadQueries readQueries;

    public GetOrdersQueryHandler(IOrdersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<PagedList<OrderResponse>> handle(GetOrdersQuery q) {
        int page = Math.max(1, q.page());
        int pageSize = Math.clamp(q.pageSize(), 1, 100);
        String status = (q.status() == null || q.status().isBlank()) ? null : q.status().trim();
        PagedList<OrderRow> rows = readQueries.findOrders(q.customerId(), status, page, pageSize);
        List<OrderResponse> items = rows.items().stream().map(OrderResponse::fromRow).toList();
        return Result.success(PagedList.of(items, rows.page(), rows.pageSize(), rows.totalCount()));
    }
}
