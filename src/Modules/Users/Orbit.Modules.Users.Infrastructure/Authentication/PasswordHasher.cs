using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using Orbit.Modules.Users.Domain.Abstractions;
using Org.BouncyCastle.Crypto.Generators;
using Org.BouncyCastle.Crypto.Parameters;

namespace Orbit.Modules.Users.Infrastructure.Authentication;

internal sealed class PasswordHasher : IPasswordHasher
{
    private const int SaltSize = 16;
    private const int HashSize = 32;
    private const int Argon2MemoryKiB = 19_456;
    private const int Argon2Iterations = 2;
    private const int Argon2Parallelism = 1;
    private const int LegacyPbkdf2Iterations = 100_000;
    private static readonly HashAlgorithmName LegacyPbkdf2Algorithm = HashAlgorithmName.SHA512;

    public string Hash(string password)
    {
        byte[] salt = RandomNumberGenerator.GetBytes(SaltSize);
        return HashWithSalt(password, salt);
    }

    internal static string HashWithSalt(string password, byte[] salt)
    {
        byte[] hash = DeriveArgon2id(password, salt, Argon2MemoryKiB, Argon2Iterations, Argon2Parallelism, HashSize);
        string saltB64 = Convert.ToBase64String(salt).TrimEnd('=');
        string hashB64 = Convert.ToBase64String(hash).TrimEnd('=');
        return $"$argon2id$v=19$m={Argon2MemoryKiB},t={Argon2Iterations},p={Argon2Parallelism}${saltB64}${hashB64}";
    }

    public bool Verify(string password, string passwordHash)
    {
        if (string.IsNullOrWhiteSpace(passwordHash))
        {
            return false;
        }

        return passwordHash.StartsWith("$argon2id$", StringComparison.Ordinal)
            ? VerifyArgon2idPhc(password, passwordHash)
            : VerifyLegacyPbkdf2(password, passwordHash);
    }

    private static bool VerifyArgon2idPhc(string password, string phcHash)
    {
        string[] parts = phcHash.Split('$');
        if (parts.Length != 6 ||
            !string.Equals(parts[1], "argon2id", StringComparison.Ordinal) ||
            !string.Equals(parts[2], "v=19", StringComparison.Ordinal))
        {
            return false;
        }

        if (!TryParseArgon2Params(parts[3], out int memoryKiB, out int iterations, out int parallelism) ||
            !TryDecodeUnpaddedBase64(parts[4], out byte[] salt) ||
            !TryDecodeUnpaddedBase64(parts[5], out byte[] expectedHash) ||
            salt.Length < 8 ||
            expectedHash.Length < 16)
        {
            return false;
        }

        byte[] computed = DeriveArgon2id(password, salt, memoryKiB, iterations, parallelism, expectedHash.Length);
        return CryptographicOperations.FixedTimeEquals(expectedHash, computed);
    }

    private static bool VerifyLegacyPbkdf2(string password, string legacyHash)
    {
        string[] parts = legacyHash.Split('-');
        if (parts.Length != 2 || parts[0].Length != HashSize * 2 || parts[1].Length == 0 || parts[1].Length % 2 != 0)
        {
            return false;
        }

        try
        {
            byte[] expectedHash = Convert.FromHexString(parts[0]);
            byte[] salt = Convert.FromHexString(parts[1]);
            byte[] inputHash = Rfc2898DeriveBytes.Pbkdf2(password, salt, LegacyPbkdf2Iterations, LegacyPbkdf2Algorithm, HashSize);
            return CryptographicOperations.FixedTimeEquals(expectedHash, inputHash);
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static bool TryParseArgon2Params(string paramSegment, out int memoryKiB, out int iterations, out int parallelism)
    {
        memoryKiB = 0;
        iterations = 0;
        parallelism = 0;

        foreach (string token in paramSegment.Split(','))
        {
            string[] kv = token.Split('=');
            if (kv.Length != 2 || !int.TryParse(kv[1], NumberStyles.None, CultureInfo.InvariantCulture, out int val))
            {
                return false;
            }

            switch (kv[0])
            {
                case "m":
                    memoryKiB = val;
                    break;
                case "t":
                    iterations = val;
                    break;
                case "p":
                    parallelism = val;
                    break;
                default:
                    return false;
            }
        }

        return memoryKiB is >= 8 and <= 524_288
            && iterations is >= 1 and <= 32
            && parallelism is >= 1 and <= 16;
    }

    private static bool TryDecodeUnpaddedBase64(string value, out byte[] decoded)
    {
        decoded = [];
        if (string.IsNullOrEmpty(value))
        {
            return false;
        }

        int remainder = value.Length % 4;
        if (remainder == 1)
        {
            return false;
        }

        string padded = remainder == 0 ? value : value.PadRight(value.Length + (4 - remainder), '=');
        try
        {
            decoded = Convert.FromBase64String(padded);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static byte[] DeriveArgon2id(
        string password,
        byte[] salt,
        int memoryKiB,
        int iterations,
        int parallelism,
        int hashSize)
    {
        Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.Argon2id)
            .WithVersion(Argon2Parameters.Version13)
            .WithMemoryAsKB(memoryKiB)
            .WithIterations(iterations)
            .WithParallelism(parallelism)
            .WithSalt(salt)
            .Build();

        Argon2BytesGenerator generator = new();
        generator.Init(parameters);

        byte[] output = new byte[hashSize];
        generator.GenerateBytes(Encoding.UTF8.GetBytes(password), output);
        return output;
    }
}
