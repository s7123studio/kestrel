# Kestrel Debian 13 Private APT Metapackages Specification
# Built with `equivs-build` and published to https://apt.kestrel.dev/debian

Section: metapackages
Priority: optional
Homepage: https://github.com/kestrel-linux/kestrel
Standards-Version: 4.7.0

Package: kestrel-dev-fullstack
Version: 1.0.0
Maintainer: Kestrel Maintainers <maintainers@kestrel.dev>
Architecture: arm64
Depends: git, neovim, tmux, ripgrep, fd-find, build-essential, cmake, pkg-config, libssl-dev, python3, python3-venv, python3-pip, nodejs, npm, curl, jq
Description: Kestrel Full-Stack Developer Profile
 Curated developer toolchain overlay for Kestrel Debian 13 ARM64 workstation.
