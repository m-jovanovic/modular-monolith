using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using Xunit;

namespace ModularMonolith.UnitTests.Domain;

public sealed class CommonDomainAndApplicationTests
{
    [Fact]
    public void ValidationError_CarriesEveryFieldError()
    {
        Error e1 = Error.Problem("Field.A", "A invalid");
        Error e2 = Error.Problem("Field.B", "B invalid");

        ValidationError validationError = new([e1, e2]);

        Assert.Equal("General.Validation", validationError.Code);
        Assert.Equal(ErrorType.Validation, validationError.Type);
        Assert.Equal([e1, e2], validationError.Errors);
    }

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
    public void PagedList_ComputesHasNextPageAndHasPreviousPageAccurately()
    {
        PagedList<int> firstPage = new([1, 2], Page: 1, PageSize: 2, TotalCount: 5);
        Assert.True(firstPage.HasNextPage);
        Assert.False(firstPage.HasPreviousPage);
        Assert.Equal(2, firstPage.Items.Count);

        PagedList<int> middlePage = new([3, 4], Page: 2, PageSize: 2, TotalCount: 5);
        Assert.True(middlePage.HasNextPage);
        Assert.True(middlePage.HasPreviousPage);

        PagedList<int> lastPage = new([5], Page: 3, PageSize: 2, TotalCount: 5);
        Assert.False(lastPage.HasNextPage);
        Assert.True(lastPage.HasPreviousPage);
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
