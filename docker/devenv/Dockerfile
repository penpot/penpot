FROM dhi.io/debian-base:trixie-debian13-dev@sha256:7771fbda3978473c89a37d7da1b04adb4cb7699a2c1dc2edd0817aa47855725b AS base

ENV LANG='C.UTF-8' \
    LC_ALL='C.UTF-8' \
    DEBIAN_FRONTEND=noninteractive

RUN set -ex; \
    # git from trixie-backports: worktrees with relative paths, which git reads
    # from the host and from the container alike, need git 2.48 or later, and
    # trixie has 2.47.
    printf '%s\n' \
        'Types: deb' \
        'URIs: http://deb.debian.org/debian' \
        'Suites: trixie-backports' \
        'Components: main' \
        'Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp' \
        > /etc/apt/sources.list.d/backports.sources; \
    apt-get -qq update; \
    apt-get -qq -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" dist-upgrade; \
    apt-get -qqy --no-install-recommends install -t trixie-backports git; \
    apt-get -qqy --no-install-recommends install \
        python3 \
        unzip \
        rsync \
        wget \
        sudo \
        libpam-modules \
        libpam-runtime \
        tmux \
        vim \
        curl \
        bash \
        openssh-client \
        ripgrep \
        \
        curl \
        ca-certificates \
        \
        binutils \
        build-essential autoconf libtool pkg-config \
    ; \
    mkdir -p /usr/lib/pam.d; \
    printf '%s\n' \
        '#%PAM-1.0' \
        'auth       required   pam_unix.so nullok' \
        'account    required   pam_unix.so' \
        'password   required   pam_unix.so' \
        'session    required   pam_unix.so' \
        'session    required   pam_limits.so' \
        | tee /etc/pam.d/sudo /usr/lib/pam.d/sudo > /dev/null; \
    printf '%s\n' \
        '#%PAM-1.0' \
        'auth       required   pam_deny.so' \
        'account    required   pam_deny.so' \
        'password   required   pam_deny.so' \
        'session    required   pam_deny.so' \
        | tee /etc/pam.d/other /usr/lib/pam.d/other > /dev/null; \
    if [ ! -s /etc/nsswitch.conf ]; then \
        printf '%s\n' \
            'passwd:         files' \
            'group:          files' \
            'shadow:         files' \
            'gshadow:        files' \
            'hosts:          files dns' \
            'networks:       files' \
            'protocols:      files' \
            'services:       files' \
            'ethers:         files' \
            'rpc:            files' \
            'netgroup:       files' \
            > /etc/nsswitch.conf; \
    fi

################################################################################
## NODE SETUP
################################################################################

FROM base AS setup-node

ENV NODE_VERSION=v24.24.0 \
    PNPM_VERSION=12.29.0 \
    PATH=/opt/node/bin:$PATH

RUN set -eux; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         OPENSSL_ARCH='linux-aarch64'; \
         BINARY_URL="https://nodejs.org/dist/${NODE_VERSION}/node-${NODE_VERSION}-linux-arm64.tar.gz"; \
         NODE_SHA256='b6f6681e3560e4d61ffbcd6686e25640624276f4b6b28015647bbeee0fb9a5a8'; \
         PNPM_ARCH='arm64'; \
         PNPM_SHA256='62da1af9a1f23233c9871b5501cfc5ba380d985f9e584018871314d7359780e2'; \
         ;; \
       amd64|x86_64) \
         OPENSSL_ARCH='linux-x86_64'; \
         BINARY_URL="https://nodejs.org/dist/${NODE_VERSION}/node-${NODE_VERSION}-linux-x64.tar.gz"; \
         NODE_SHA256='dde10a3a9dc4b3a942ecd0aef322dd9ed3ad869eebe7988cfba8101efd6ea937'; \
         PNPM_ARCH='x64'; \
         PNPM_SHA256='a53b536f534d100d1b1d7e7409495910bd52b2014a73156ae1dd463db8b61eaf'; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    curl -LfsSo /tmp/nodejs.tar.gz ${BINARY_URL}; \
    echo "${NODE_SHA256} */tmp/nodejs.tar.gz" | sha256sum -c -; \
    mkdir -p /opt/node; \
    cd /opt/node; \
    tar -xf /tmp/nodejs.tar.gz --strip-components=1; \
    PNPM_URL="https://github.com/pnpm/pnpm/releases/download/v${PNPM_VERSION}/pnpm-linux-${PNPM_ARCH}.tar.gz"; \
    curl -LfsSo /tmp/pnpm.tar.gz "${PNPM_URL}"; \
    echo "${PNPM_SHA256} */tmp/pnpm.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/pnpm.tar.gz -C /opt/node/bin pnpm; \
    chmod 755 /opt/node/bin/pnpm; \
    chown -R root /opt/node; \
    find /opt/node/include/node/openssl/archs -mindepth 1 -maxdepth 1 ! -name "$OPENSSL_ARCH" -exec rm -rf {} \; ; \
    rm -f /tmp/nodejs.tar.gz /tmp/pnpm.tar.gz;

################################################################################
## CADDYSERVER SETUP
################################################################################

FROM base AS setup-caddy

ENV CADDY_VERSION=2.11.9

RUN set -eux; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/caddyserver/caddy/releases/download/v${CADDY_VERSION}/caddy_${CADDY_VERSION}_linux_arm64.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/caddyserver/caddy/releases/download/v${CADDY_VERSION}/caddy_${CADDY_VERSION}_linux_amd64.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    curl -LfsSo /tmp/caddy.tar.gz ${BINARY_URL}; \
    mkdir -p /tmp/caddy; \
    cd /tmp/caddy; \
    tar -xf /tmp/caddy.tar.gz; \
    chown -R root /tmp/caddy; \
    mv /tmp/caddy/caddy /usr/bin/; \
    rm -rf /tmp/caddy.tar.gz; \
    rm -rf /tmp/caddy;

################################################################################
## JVM SETUP
################################################################################

FROM base AS setup-jvm

# https://clojure.org/releases/tools
ENV CLOJURE_VERSION=1.12.8.1686

RUN set -eux; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         ESUM='18875b92ad2535230a13175f718933f7cc0593b4affa2dab442815ec245dacbb'; \
         BINARY_URL='https://cdn.azul.com/zulu/bin/zulu27.30.201-ca-jdk27.0.1.1-linux_aarch64.tar.gz'; \
         ;; \
       amd64|x86_64) \
         ESUM='c4d7bf4c80a21e935187ecdcb111e4b2f14e1fdd18364974fe7f7da54b12bea0'; \
         BINARY_URL='https://cdn.azul.com/zulu/bin/zulu27.30.201-ca-jdk27.0.1.1-linux_x64.tar.gz'; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    curl -LfsSo /tmp/openjdk.tar.gz ${BINARY_URL}; \
    echo "${ESUM} */tmp/openjdk.tar.gz" | sha256sum -c -; \
    mkdir -p /opt/jdk; \
    cd /opt/jdk; \
    tar -xf /tmp/openjdk.tar.gz --strip-components=1; \
    rm -rf /tmp/openjdk.tar.gz;

RUN set -ex; \
    curl -LfsSo /tmp/clojure.sh https://download.clojure.org/install/linux-install-$CLOJURE_VERSION.sh; \
    chmod +x /tmp/clojure.sh; \
    mkdir -p /opt/clojure; \
    /tmp/clojure.sh --prefix /opt/clojure; \
    rm -rf /tmp/clojure.sh;

################################################################################
## RUST SETUP
################################################################################

FROM base AS setup-rust

# Install Rust toolchain
ENV PATH=/opt/cargo/bin:$PATH \
    RUSTUP_HOME=/opt/rustup \
    CARGO_HOME=/opt/cargo \
    RUSTUP_VERSION=1.28.2 \
    RUST_VERSION=1.99.0 \
    EMSCRIPTEN_VERSION=4.0.6

WORKDIR /opt

RUN set -eux; \
    # Same steps as in Rust official Docker image https://github.com/rust-lang/docker-rust/blob/9f287282d513a84cb7c7f38f197838f15d37b6a9/1.81.0/bookworm/Dockerfile
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
        'amd64') \
            rustArch='x86_64-unknown-linux-gnu'; \
            rustupSha256='20a06e644b0d9bd2fbdbfd52d42540bdde820ea7df86e92e533c073da0cdd43c'; \
            ;; \
        'arm64') \
            rustArch='aarch64-unknown-linux-gnu'; \
            rustupSha256='e3853c5a252fca15252d07cb23a1bdd9377a8c6f3efa01531109281ae47f841c'; \
            ;; \
    *) echo >&2 "unsupported architecture: ${dpkgArch}"; exit 1 ;; \
    esac; \
    wget "https://static.rust-lang.org/rustup/archive/${RUSTUP_VERSION}/${rustArch}/rustup-init"; \
    echo "${rustupSha256} *rustup-init" | sha256sum -c -; \
    chmod +x rustup-init; \
    ./rustup-init -y --no-modify-path --profile minimal --default-toolchain $RUST_VERSION --default-host ${rustArch}; \
    rm rustup-init; \
    rustup component add rustfmt; \
    rustup component add clippy; \
    git clone https://github.com/emscripten-core/emsdk.git; \
    cd emsdk; \
    ./emsdk install $EMSCRIPTEN_VERSION; \
    ./emsdk activate $EMSCRIPTEN_VERSION; \
    rustup target add wasm32-unknown-emscripten; \
    cargo install cargo-watch;

################################################################################
## UTILS SETUP
################################################################################

FROM base AS setup-utils

ENV CLJKONDO_VERSION=2026.12.01 \
    BABASHKA_VERSION=1.13.230 \
    CLJFMT_VERSION=0.16.6 \
    PIXI_VERSION=0.86.0 \
    GITHUB_CLI_VERSION=2.106.1 \
    AWS_CLI_VERSION=2.43.3 \
    UV_VERSION=0.13.13 \
    UV_TOOL_DIR=/opt/uv/tools \
    UV_TOOL_BIN_DIR=/opt/utils/bin \
    UV_PYTHON_INSTALL_DIR=/opt/uv/python \
    SERENA_VERSION=2.1.0
# NOTE: When updating SERENA_VERSION, also update SERENA_UPDATE_VERSION in docker-compose.main.yml.
#   The latter results in a dynamic update without rebuilding the image, so it must never be lower than SERENA_VERSION here.

RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/clj-kondo/clj-kondo/releases/download/v$CLJKONDO_VERSION/clj-kondo-$CLJKONDO_VERSION-linux-aarch64.zip"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/clj-kondo/clj-kondo/releases/download/v$CLJKONDO_VERSION/clj-kondo-$CLJKONDO_VERSION-linux-amd64.zip"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    cd /tmp; \
    curl -LfsSo /tmp/clj-kondo.zip ${BINARY_URL}; \
    mkdir -p /opt/utils/bin; \
    cd /opt/utils/bin; \
    unzip /tmp/clj-kondo.zip; \
    rm -rf /tmp/clj-kondo.zip;

RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/babashka/babashka/releases/download/v$BABASHKA_VERSION/babashka-$BABASHKA_VERSION-linux-aarch64-static.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/babashka/babashka/releases/download/v$BABASHKA_VERSION/babashka-$BABASHKA_VERSION-linux-amd64-static.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    cd /tmp; \
    curl -LfsSo /tmp/babashka.tar.gz ${BINARY_URL}; \
    cd /opt/utils/bin; \
    tar -xf /tmp/babashka.tar.gz; \
    rm -rf /tmp/babashka.tar.gz;

RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/prefix-dev/pixi/releases/download/v$PIXI_VERSION/pixi-aarch64-unknown-linux-musl.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/prefix-dev/pixi/releases/download/v$PIXI_VERSION/pixi-x86_64-unknown-linux-musl.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    cd /tmp; \
    curl -LfsSo /tmp/pixi.tar.gz ${BINARY_URL}; \
    cd /opt/utils/bin; \
    tar -xf /tmp/pixi.tar.gz; \
    rm -rf /tmp/pixi.tar.gz;

RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/weavejester/cljfmt/releases/download/${CLJFMT_VERSION}/cljfmt-${CLJFMT_VERSION}-linux-aarch64.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/weavejester/cljfmt/releases/download/${CLJFMT_VERSION}/cljfmt-${CLJFMT_VERSION}-linux-amd64.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    cd /tmp; \
    curl -LfsSo /tmp/cljfmt.tar.gz ${BINARY_URL}; \
    cd /opt/utils/bin; \
    tar -xf /tmp/cljfmt.tar.gz; \
    rm -rf /tmp/cljfmt.tar.gz;


RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/cli/cli/releases/download/v${GITHUB_CLI_VERSION}/gh_${GITHUB_CLI_VERSION}_linux_arm64.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/cli/cli/releases/download/v${GITHUB_CLI_VERSION}/gh_${GITHUB_CLI_VERSION}_linux_amd64.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    cd /tmp; \
    curl -LfsSo /tmp/gh.tar.gz ${BINARY_URL}; \
    mkdir /opt/gh; \
    cd /opt/gh; \
    tar -xv --strip-components=1 -f /tmp/gh.tar.gz; \
    rm -rf /tmp/gh.tar.gz;

# Install AWS CLI
RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_ARCH="aarch64"; \
         BINARY_SHA256="e73c277e4e1f3e374092915ab9eaff6622578fae64ea4bb27dbdf073acf20ca7"; \
         ;; \
       amd64|x86_64) \
         BINARY_ARCH="x86_64"; \
         BINARY_SHA256="9308a3d27aa5f34985ed59ff79bfd29b5378d407eee9d507f86e8f8da5a17919"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    BINARY_URL="https://awscli.amazonaws.com/awscli-exe-linux-${BINARY_ARCH}-${AWS_CLI_VERSION}.zip"; \
    curl -LfsSo /tmp/awscliv2.zip ${BINARY_URL}; \
    echo "${BINARY_SHA256} */tmp/awscliv2.zip" | sha256sum -c -; \
    cd /tmp; \
    unzip -q awscliv2.zip; \
    ./aws/install --install-dir /opt/utils/aws-cli --bin-dir /opt/utils/bin; \
    rm -rf /tmp/aws /tmp/awscliv2.zip;

# Install uv
RUN set -ex; \
    ARCH="$(dpkg --print-architecture)"; \
    case "${ARCH}" in \
       aarch64|arm64) \
         BINARY_URL="https://github.com/astral-sh/uv/releases/download/${UV_VERSION}/uv-aarch64-unknown-linux-musl.tar.gz"; \
         ;; \
       amd64|x86_64) \
         BINARY_URL="https://github.com/astral-sh/uv/releases/download/${UV_VERSION}/uv-x86_64-unknown-linux-musl.tar.gz"; \
         ;; \
       *) \
         echo "Unsupported arch: ${ARCH}"; \
         exit 1; \
         ;; \
    esac; \
    curl -LfsSo /tmp/uv.tar.gz ${BINARY_URL}; \
    cd /opt/utils/bin; \
    tar -xf /tmp/uv.tar.gz --strip-components=1; \
    rm -rf /tmp/uv.tar.gz;

# Install uv-managed tools
RUN set -ex; \
    /opt/utils/bin/uv tool install -p 3.13 \
        "serena-agent@${SERENA_VERSION}" \
        --prerelease=allow;

################################################################################
## DEVENV BASE
################################################################################

FROM base AS devenv-base

RUN set -ex; \
    apt-get -qq update; \
    apt-get -qqy --no-install-recommends install passwd; \
    groupadd -f users; \
    useradd -u 1000 -m -d /home/penpot -G users -s /bin/bash penpot; \
    passwd penpot -d; \
    echo "penpot ALL=(ALL) NOPASSWD:ALL" >> /etc/sudoers

RUN set -ex; \
    apt-get -qq update; \
    apt-get -qq -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" dist-upgrade; \
    apt-get -qqy --no-install-recommends install init-system-helpers; \
    apt-get -qqy install --no-install-recommends \
      redis-tools \
      gnupg2 \
      rlwrap \
      file \
      less \
      jq \
      nginx \
      fd-find \
      bat \
      gettext \
      \
      fontconfig \
      woff-tools \
      woff2 \
      python3-tabulate \
      python3-yaml \
      fontforge \
      \
      xvfb \
      xauth \
      libvulkan1 \
      fonts-noto-color-emoji \
      fonts-unifont \
      libfontconfig1 \
      libfontconfig-dev \
      libfreetype6 \
      libfreetype-dev \
      xfonts-cyrillic \
      xfonts-scalable \
      fonts-liberation \
      fonts-ipafont-gothic \
      fonts-wqy-zenhei \
      fonts-tlwg-loma-otf \
      fonts-freefont-ttf \
      poppler-utils \
      \
      libasound2 \
      libatk-bridge2.0-0 \
      libatk1.0-0 \
      libatspi2.0-0 \
      libavcodec61 \
      libcairo2 \
      libcups2 \
      libdbus-1-3 \
      libdbus-glib-1-2 \
      libdrm2 \
      libegl1 \
      libgbm1 \
      libglib2.0-0 \
      libnspr4 \
      libnss3 \
      libpango-1.0-0 \
      libx11-6 \
      libxcb1 \
      libxcomposite1 \
      libxdamage1 \
      libxext6 \
      libxfixes3 \
      libxkbcommon0 \
      libxrandr2 \
      libxtst6 \
      \
      libpng16-16 \
      libjpeg62-turbo \
      libtiff6 \
      libwebp7 \
      libfreetype6 \
      libfontconfig1 \
      libglib2.0-0 \
      libxml2 \
      liblcms2-2 \
      libheif1 \
      libopenjp2-7 \
      libzstd1 \
      librsvg2-2 \
      libgomp1 \
      libwebpmux3 \
      libwebpdemux2 \
      libzip5 \
    ; \
    rm -rf /var/lib/apt/lists/*; \
    mkdir -p /usr/local/bin; \
    ln -sf /usr/bin/fdfind /usr/local/bin/fd; \
    ln -sf /usr/bin/batcat /usr/local/bin/bat;

RUN set -ex; \
    install -d /usr/share/postgresql-common/pgdg; \
    curl -o /usr/share/postgresql-common/pgdg/apt.postgresql.org.asc --fail https://www.postgresql.org/media/keys/ACCC4CF8.asc; \
    echo "deb [signed-by=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc] https://apt.postgresql.org/pub/repos/apt trixie-pgdg main" >> /etc/apt/sources.list.d/postgresql.list; \
    printf '%s\n' \
        'Package: postgresql-16 postgresql-18 postgresql-client-16 postgresql-client-18 postgresql-common postgresql-client-common' \
        'Pin: release n=trixie-pgdg' \
        'Pin-Priority: 1001' \
        > /etc/apt/preferences.d/postgresql-pgdg; \
    apt-get -qq update; \
    for package in postgresql-common postgresql-client-common postgresql-16 postgresql-client-16 postgresql-18 postgresql-client-18; do \
        version="$(dpkg-query -W -f='${db:Status-Status} ${Version}' "$package" 2>/dev/null || true)"; \
        case "$version" in \
            'installed '*) case "$version" in *.pgdg*) ;; *) echo "Incompatible preinstalled package: $package ($version)" >&2; exit 1 ;; esac ;; \
        esac; \
    done; \
    if [ -e /usr/sbin/policy-rc.d ]; then mv /usr/sbin/policy-rc.d /usr/sbin/policy-rc.d.saved; fi; \
    printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d; \
    chmod +x /usr/sbin/policy-rc.d; \
    apt-get -qqy --no-install-recommends install postgresql-common; \
    echo 'create_main_cluster = false' >> /etc/postgresql-common/createcluster.conf; \
    apt-get -qqy --no-install-recommends install postgresql-16 postgresql-client-16 postgresql-18 postgresql-client-18 valkey-server; \
    for package in postgresql-common postgresql-client-common postgresql-16 postgresql-client-16 postgresql-18 postgresql-client-18; do \
        case "$(dpkg-query -W -f='${Version}' "$package")" in \
            *.pgdg*) ;; \
            *) echo "Expected PGDG package: $package" >&2; exit 1 ;; \
        esac; \
    done; \
    update-rc.d postgresql disable; \
    update-rc.d valkey-server disable; \
    install -d /etc/systemd/system; \
    ln -sf /dev/null /etc/systemd/system/postgresql.service; \
    ln -sf /dev/null /etc/systemd/system/valkey-server.service; \
    test -x /usr/bin/valkey-server; \
    test -z "$(pg_lsclusters --no-header)"; \
    for version in 16 18; do \
        for bin in initdb pg_ctl postgres createdb psql; do \
            test -x "/usr/lib/postgresql/${version}/bin/${bin}"; \
        done; \
    done; \
    rm /usr/sbin/policy-rc.d; \
    if [ -e /usr/sbin/policy-rc.d.saved ]; then mv /usr/sbin/policy-rc.d.saved /usr/sbin/policy-rc.d; fi; \
    apt-get clean; \
    rm -rf /var/lib/apt/lists/*;


################################################################################
## DEVENV
################################################################################

FROM devenv-base AS devenv
LABEL maintainer="Penpot <docker@penpot.app>"

ENV LANG='C.UTF-8' \
    LC_ALL='C.UTF-8' \
    DEBIAN_FRONTEND="noninteractive" \
    JAVA_HOME="/opt/jdk" \
    CARGO_HOME="/opt/cargo" \
    RUSTUP_HOME="/opt/rustup" \
    UV_TOOL_DIR="/opt/uv/tools" \
    UV_TOOL_BIN_DIR="/opt/utils/bin" \
    UV_PYTHON_INSTALL_DIR="/opt/uv/python" \
    SERENA_HOME="/home/penpot/.serena" \
    SERENA_CONTEXT="claude-code" \
    PATH="/opt/jdk/bin:/opt/gh/bin:/opt/utils/bin:/opt/clojure/bin:/opt/node/bin:/opt/imagick/bin:/opt/cargo/bin:$PATH"

COPY --from=penpotapp/imagemagick:7.1.2-32 /opt/imagick /opt/imagick
COPY --from=setup-jvm /opt/jdk /opt/jdk
COPY --from=setup-jvm /opt/clojure /opt/clojure
COPY --from=setup-node /opt/node /opt/node
COPY --from=setup-utils /opt/utils /opt/utils
COPY --from=setup-utils /opt/gh /opt/gh
COPY --from=setup-utils /opt/uv /opt/uv
COPY --from=setup-rust /opt/cargo /opt/cargo
COPY --from=setup-rust /opt/rustup /opt/rustup
COPY --from=setup-rust /opt/emsdk /opt/emsdk
COPY --from=setup-caddy /usr/bin/caddy /usr/bin/caddy

COPY files/nginx.conf /etc/nginx/nginx.conf
COPY files/nginx-mime.types /etc/nginx/mime.types
COPY files/penpot-checkout.conf /etc/nginx/penpot-checkout.conf
COPY files/select-worktree /usr/local/bin/select-worktree
COPY files/phantomjs-mock /usr/bin/phantomjs

COPY files/bashrc         /root/.bashrc
COPY files/vimrc          /root/.vimrc
COPY files/tmux.conf      /root/.tmux.conf
COPY files/sudoers        /etc/sudoers

COPY files/Caddyfile           /home/
COPY files/serena_config.yml   /home/serena_config.yml
COPY files/selfsigned.crt      /home/
COPY files/selfsigned.key      /home/
COPY files/start-tmux.sh       /home/start-tmux.sh
COPY files/entrypoint.sh       /home/entrypoint.sh
COPY files/init.sh             /home/init.sh
RUN chmod 0755 /usr/local/bin/select-worktree

ENTRYPOINT ["/home/entrypoint.sh"]
CMD ["/home/init.sh"]
