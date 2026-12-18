You are working in a git repository in the current directory. Implement the feature below in the
{{RUNTIME_LABEL}} implementation of this application, which lives in `{{RUNTIME_PATH}}`. The other language
implementations in the repository do not need to change.

{{TASK}}

Environment notes:
- Run `source /opt/bench-tools/env.sh` in each shell to put .NET 11, Go 1.27, Node 26, Java 27 with Maven, Rust and
  Python 3.15 on the PATH.
- Docker works, for example to start PostgreSQL 18 on a free host port (other jobs may be running, so don't
  assume 5432 or 8080 are free, and only stop containers you started):
  `docker run -d -p 127.0.0.1::5432 -e POSTGRES_PASSWORD=postgres postgres:18-alpine`, then `docker port <id>`.
- Building the repository's Dockerfiles does not work here, because operating-system package mirrors are blocked.
  Build and run natively instead.
- Nobody will answer questions. Work until the feature is complete and the codebase is in a state you would merge,
  then commit your work to the current branch.
