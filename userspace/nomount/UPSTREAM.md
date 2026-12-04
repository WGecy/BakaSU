# NoMount upstream provenance

NoMount is vendored so `kernelsu.ko` and the NoMount driver are built by this
repository's pipeline. Only `kernel/src/` is imported; the userspace control path
is reimplemented in Rust inside `userspace/ksud`.

Upstream: https://github.com/maxsteeel/nomount, commit
`dcd77d03e9912f397a586d7da81694d1628f170e` (tag `v2.3.1`). Every imported file
is byte-identical to that revision: `kernel/src/Kconfig`, `kernel/src/Makefile`,
`kernel/src/nomount.c`, `kernel/src/nomount.h`.

## License mapping

`kernel/**` is GPL-2.0 (full text in `kernel/LICENSE`). Upstream's non-kernel
files are GPL-3.0, kept verbatim as `LICENSE` for provenance. Files authored here
(`UPSTREAM.md`, `NOTICE`, `.gitignore`, `build-lkm.sh`) are not upstream files.
BakaSU releases must keep both license texts.

## Build contract

`userspace/nomount/build-lkm.sh` copies `kernel/src/` into a temporary build
directory, builds it against `$KDIR` with the same DDK matrix as `kernelsu.ko`,
and writes the result to `$NOMOUNT_OUT`. `NOMOUNT_ARCH` selects arm64 (default)
or x86_64.
