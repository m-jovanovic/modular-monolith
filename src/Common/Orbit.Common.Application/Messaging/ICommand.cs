namespace Orbit.Common.Application.Messaging;

public interface IBaseCommand;

public interface ICommand : IBaseCommand;

public interface ICommand<TResponse> : IBaseCommand
    where TResponse : notnull;
