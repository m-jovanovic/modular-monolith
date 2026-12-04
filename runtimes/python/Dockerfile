# syntax=docker/dockerfile:1
FROM python:3.15-slim AS verify

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

WORKDIR /build

COPY runtimes/python/pyproject.toml ./pyproject.toml
COPY runtimes/python/orbit ./orbit
COPY runtimes/python/tests ./tests

RUN pip install "ruff>=0.8.0,<1.0.0" . \
    && ruff check orbit tests \
    && python -m compileall -q orbit tests \
    && python -B -m unittest discover -s tests -v


FROM python:3.15-slim AS runtime

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PORT=8080

WORKDIR /app

COPY runtimes/python/pyproject.toml ./pyproject.toml
RUN python -c "import pathlib, subprocess, sys, tomllib; d = tomllib.loads(pathlib.Path('pyproject.toml').read_text()); subprocess.check_call([sys.executable, '-m', 'pip', 'install', 'setuptools>=68.0', *d['project']['dependencies']])" \
    && useradd --create-home --uid 10001 orbit

COPY runtimes/python/orbit ./orbit
RUN pip install --no-deps --no-build-isolation . \
    && chown -R orbit:orbit /app

USER orbit

EXPOSE 8080

CMD ["python", "-m", "orbit.api.main"]
