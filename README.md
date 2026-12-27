# wait-for-ports

A command-line utility that waits until a port is open.

When starting a PostgreSQL Docker the port on the host
is bound immediately but the server does not respond - yet.
That confuses e.g. https://github.com/vishnubob/wait-for-it

This tool solves that use-case.

## Usage

```
wait-for-ports [--timeout SECONDS] [ENDPOINT...]
```

Endpoints are `tcp://`, `telnet://`, `http://` or `https://` URIs. Without
any, they are read from the file `.wait-for-ports`, one per line, and without
that file it is `http://localhost:8080`.

It waits until all endpoints are ready. With `--timeout`, a whole number of
seconds, it gives up after that time, prints the endpoints it was still waiting
for to stderr and exits with status 1. As it tries them one after another, these
can include some that it didn't get to. An invalid timeout exits with status 2.
