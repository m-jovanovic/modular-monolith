package io.orbit.common.application;

import io.orbit.common.domain.Result;

public interface IQueryHandler<Q extends IQuery<R>, R> {
    Result<R> handle(Q query);
}
