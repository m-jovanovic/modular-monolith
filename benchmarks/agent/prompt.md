You are working in a git repository in the current directory. Implement the feature below in the
{{RUNTIME_LABEL}} implementation of this application, which lives in `{{RUNTIME_PATH}}`. The other language
implementations in the repository do not need to change.

{{TASK}}

Environment notes:
- You are inside an isolated, disposable checkout. Work directly in this directory on the current branch.
  There is no remote. Do not create a worktree, push, or open a pull request.
- .NET 11, Go 1.27, Node 26, Java 27 with Maven and Gradle, Rust and Python 3.15 are on PATH.
- PostgreSQL 18 is running on db:5432. DATABASE_URL and ConnectionStrings__Database are set.
  Use native commands here. The Docker daemon is outside this container.
- Nobody will answer questions. Finish the feature and commit your changes locally.
