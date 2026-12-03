package io.orbit.common.application;

import io.orbit.common.domain.Result;

public interface ICommandHandler<C extends ICommand<R>, R> {
    Result<R> handle(C command);
}
