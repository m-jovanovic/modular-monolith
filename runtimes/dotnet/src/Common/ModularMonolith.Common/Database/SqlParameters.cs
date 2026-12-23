using System.Collections.Concurrent;
using System.Linq.Expressions;
using System.Reflection;
using System.Text.RegularExpressions;
using Npgsql;

namespace ModularMonolith.Common.Database;

/// <summary>
/// Turns a statement and its parameter object (usually an anonymous type) into one <see cref="NpgsqlBatchCommand"/>,
/// which Dapper cannot fill. Named parameters (<c>@Name</c>) become positional ones (<c>$1</c>), which Npgsql would
/// otherwise do by parsing the text on every call. Each statement is translated, and its reader compiled, once.
/// </summary>
internal static partial class SqlParameters
{
    private static readonly ConcurrentDictionary<(string Sql, Type Type), Statement> Statements = new();

    private sealed record Statement(string Sql, Func<object, NpgsqlParameter[]> ReadParameters);

    // String literals match first, so an @ inside one stays as it is.
    [GeneratedRegex("'[^']*'|@(?<name>[A-Za-z_][A-Za-z0-9_]*)")]
    private static partial Regex ParameterNames();

    public static NpgsqlBatchCommand Command(string sql, object parameters)
    {
        Statement statement = Statements.GetOrAdd((sql, parameters.GetType()), key => Translate(key.Sql, key.Type));
        NpgsqlBatchCommand command = new(statement.Sql);
        foreach (NpgsqlParameter parameter in statement.ReadParameters(parameters))
        {
            command.Parameters.Add(parameter);
        }

        return command;
    }

    private static Statement Translate(string sql, Type type)
    {
        List<PropertyInfo> used = [];
        string positional = ParameterNames().Replace(sql, match =>
        {
            if (!match.Groups["name"].Success)
            {
                return match.Value;
            }

            PropertyInfo property = type.GetProperty(match.Groups["name"].Value, BindingFlags.Public | BindingFlags.Instance)
                ?? throw new InvalidOperationException($"The parameters have no value for {match.Value}.");
            int index = used.IndexOf(property);
            if (index < 0)
            {
                index = used.Count;
                used.Add(property);
            }

            return $"${index + 1}";
        });

        return new Statement(positional, CompileReader(type, used));
    }

    private static Func<object, NpgsqlParameter[]> CompileReader(Type type, IEnumerable<PropertyInfo> properties)
    {
        ParameterExpression source = Expression.Parameter(typeof(object));
        IEnumerable<Expression> parameters = properties.Select(property =>
        {
            Type parameterType = typeof(NpgsqlParameter<>).MakeGenericType(property.PropertyType);
            return Expression.MemberInit(
                Expression.New(parameterType),
                Expression.Bind(
                    parameterType.GetProperty(nameof(NpgsqlParameter<int>.TypedValue))!,
                    Expression.Property(Expression.Convert(source, type), property)));
        });

        return Expression
            .Lambda<Func<object, NpgsqlParameter[]>>(Expression.NewArrayInit(typeof(NpgsqlParameter), parameters), source)
            .Compile();
    }
}
