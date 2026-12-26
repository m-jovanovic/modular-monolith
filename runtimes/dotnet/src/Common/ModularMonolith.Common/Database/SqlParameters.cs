using System.Collections.Concurrent;
using System.Linq.Expressions;
using System.Reflection;
using Npgsql;

namespace ModularMonolith.Common.Database;

/// <summary>
/// Turns a parameter object (usually an anonymous type) into the typed parameters of one
/// <see cref="NpgsqlBatchCommand"/>, which Dapper cannot fill. The reader of each type is compiled once.
/// </summary>
internal static class SqlParameters
{
    private static readonly ConcurrentDictionary<Type, Func<object, NpgsqlParameter[]>> Readers = new();

    public static NpgsqlBatchCommand Command(string sql, object parameters)
    {
        NpgsqlBatchCommand command = new(sql);
        foreach (NpgsqlParameter parameter in Readers.GetOrAdd(parameters.GetType(), CompileReader)(parameters))
        {
            command.Parameters.Add(parameter);
        }

        return command;
    }

    private static Func<object, NpgsqlParameter[]> CompileReader(Type type)
    {
        ParameterExpression source = Expression.Parameter(typeof(object));
        IEnumerable<Expression> parameters = type
            .GetProperties(BindingFlags.Public | BindingFlags.Instance)
            .Select(property =>
            {
                ConstructorInfo constructor = typeof(NpgsqlParameter<>)
                    .MakeGenericType(property.PropertyType)
                    .GetConstructor([typeof(string), property.PropertyType])!;
                return Expression.New(
                    constructor,
                    Expression.Constant(property.Name),
                    Expression.Property(Expression.Convert(source, type), property));
            });

        return Expression
            .Lambda<Func<object, NpgsqlParameter[]>>(Expression.NewArrayInit(typeof(NpgsqlParameter), parameters), source)
            .Compile();
    }
}
