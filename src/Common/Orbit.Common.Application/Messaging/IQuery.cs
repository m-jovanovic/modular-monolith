namespace Orbit.Common.Application.Messaging;

public interface IQuery<TResponse>
    where TResponse : notnull;
