using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using Xunit;

namespace ModularMonolith.UnitTests.Domain;

public sealed class CommonDomainAndApplicationTests
{
    [Fact]
    public void Result_SuccessFailureValidationFailureAndValueOrThrow_BehaveCorrectly()
    {
        Result ok = Result.Success();
        Assert.True(ok.IsSuccess);
        Assert.False(ok.IsFailure);
        Assert.Equal(Error.None, ok.Error);

        Error err = Error.Problem("Test.Err", "Boom");
        Result fail = Result.Failure(err);
        Assert.True(fail.IsFailure);
        Assert.Equal(err, fail.Error);

        Result<string> okGeneric = Result.Success("hello");
        Assert.True(okGeneric.IsSuccess);
        Assert.Equal("hello", okGeneric.ValueOrThrow);
        Assert.Equal(Error.None, okGeneric.Error);

        Result<string> failGeneric = Result.Failure<string>(err);
        Assert.True(failGeneric.IsFailure);
        Assert.Throws<InvalidOperationException>(() => _ = failGeneric.ValueOrThrow);

        ValidationError valErr = new([err]);
        Result<string> valFail = Result.ValidationFailure<string>(valErr);
        Assert.True(valFail.IsFailure);
        Assert.Equal(valErr, valFail.Error);

        Result unitFromSuccess = okGeneric;
        Assert.True(unitFromSuccess.IsSuccess);
        Result unitFromFailure = failGeneric;
        Assert.Equal(err, unitFromFailure.Error);
    }

    [Fact]
    public void Paging_PageFarPastTheEnd_GivesAnEmptyPageInsteadOfOverflowing()
    {
        (int page, int pageSize, long offset) = Paging.Normalize(int.MaxValue, Paging.MaxPageSize);

        Assert.Equal(int.MaxValue, page);
        Assert.Equal(Paging.MaxPageSize, pageSize);
        Assert.Equal((long)(int.MaxValue - 1) * Paging.MaxPageSize, offset);
        Assert.False(new PagedList<int>([], page, pageSize, TotalCount: 5).HasNextPage);

        Assert.Equal((1, 1, 0L), Paging.Normalize(int.MinValue, int.MinValue));
    }
}
