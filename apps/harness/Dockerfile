# The harness each workspace VM runs: OpenCode V2's service, with every chat attached to
# the workspace project and terminals served by OpenCode's PTY API.
# .dockerignore admits only the files it lists, so every file this build copies must be
# listed there too, or the build fails with "not found".

# opencode ships as one self-contained binary per platform on npm; only the musl build
# runs on Alpine. It is checked against the registry's integrity hash before use, so a
# tampered tarball fails the build rather than reaching a workspace. Bumping it means both
# ARGs: the hex of `npm view @opencode/cli-linux-x64-musl@<version> dist.integrity`.
ARG OPENCODE_VERSION=2.2.5
ARG OPENCODE_SHA512=5e2e262ba044001d04e642096ed33aa4a93e9a0b4c8dba3782b5f87aef8d0e97d61a9e1e32e02fb1a5e7858609bf1ca27b695240123661d8bb437b28e323f6ba
# Alpine 3.24 packages npm 11.12.1, whose bundled tar, brace-expansion, ip-address,
# pacote, picomatch and sigstore versions have published vulnerabilities. The latest npm
# in the same major line carries those fixes; pin and verify it rather than trusting a
# mutable registry tag. Bumping NPM_VERSION means recomputing the tarball's SHA-512.
ARG NPM_VERSION=11.21.2
ARG NPM_SHA512=ec73c0a64f807e53146af4ac78bd4f9ba0a762a3081e4e77c7e2a6ba1aa64c3a8f9233cc8312294cf713aac13dd4428dc3880504957d7e75e249d1a6d435eaf4
# Alpine 3.24's py3-pip 26.1.2-r0 carries GHSA-qwm4-qh6w-59xr, fixed in pip
# 26.2.0, and the package index has no newer build. Install the verified upstream
# wheel over it rather than waiting for a rebuilt package.
ARG PIP_VERSION=26.2
ARG PIP_SHA256=931c303696af6fa3417112103b1cad26890e5a07eccb5b99783700e33f2b8aad
# Alpine 3.24's yq-go 4.53.3 bundles golang.org/x/net 0.55.0 and x/text 0.37.0,
# which have published Critical and High findings. Upstream 4.54.2 carries the
# fixed modules, so pin its static binary and verify it rather than the package.
ARG YQ_VERSION=4.54.2
ARG YQ_SHA256=44c7759059b4910827a0059a2757b22001e59360cdecdb2ef8dedc4b6c7e9f32
# Alpine 3.24's docker-cli-buildx and docker-cli-compose embed golang.org/x/net and
# github.com/klauspost/compress versions with published Critical and High findings.
# Pin the upstream plugins and verify them rather than waiting for a rebuilt package:
# compose 5.8.1 carries klauspost/compress 1.20.5, which fixes GO-2026-6865. No
# upstream release yet carries the x/net fix, and buildx 0.39.1 still bundles
# go-archive 0.2.0, so those findings stay reported.
# Alpine 3.24's docker-cli carries Go 1.26.10, which has GO-2026-6859. The official
# 29.10.1 static build carries Go 1.27.4, so pin it rather than the distro package.
ARG DOCKER_VERSION=29.10.1
ARG DOCKER_SHA256=061642059fa7f2ed9b2f04a327a951cff4249585cf04b2661c2a6539197c9962
ARG BUILDX_VERSION=0.39.0
ARG BUILDX_SHA256=5fb31a097304fbf6dd4038649a0decf32c2b9510e4047acd7d68b9d700c46194
ARG COMPOSE_VERSION=5.8.1
ARG COMPOSE_SHA256=cf2713394ca63900da5d00e0be12045634cea93a504e1ab2f2ae24eed7f2d359

FROM alpine:3.24 AS fetch
ARG OPENCODE_VERSION
ARG OPENCODE_SHA512
RUN apk add --no-cache curl \
 && curl -fsSL -o opencode.tgz \
      "https://registry.npmjs.org/@opencode/cli-linux-x64-musl/-/cli-linux-x64-musl-${OPENCODE_VERSION}.tgz" \
 && echo "${OPENCODE_SHA512}  opencode.tgz" | sha512sum -c - \
 && tar -xzf opencode.tgz \
 && install -m 0755 package/bin/opencode /opencode

FROM alpine:3.24 AS config
RUN apk add --no-cache libgcc libstdc++ jq
COPY --from=fetch /opencode /usr/local/bin/opencode
COPY opencode/ /usr/share/harness/opencode/
# Validate all profiles with the pinned binary at the same managed path as runtime.
RUN mkdir -p /tmp/workspaced-opencode \
 && ln -s /tmp/workspaced-opencode /etc/opencode \
 && for profile in openrouter openai openai-chatgpt deepseek; do \
      jq -s '.[0] * .[1]' /usr/share/harness/opencode/common.json \
        "/usr/share/harness/opencode/profiles/$profile.json" > /etc/opencode/opencode.json; \
      HOME=/stage opencode --standalone debug config > /dev/null || exit 1; \
    done

FROM alpine:3.24
ARG OPENCODE_VERSION
ARG NPM_VERSION
ARG NPM_SHA512
ARG PIP_VERSION
ARG PIP_SHA256
ARG YQ_VERSION
ARG YQ_SHA256
ARG DOCKER_VERSION
ARG DOCKER_SHA256
ARG BUILDX_VERSION
ARG BUILDX_SHA256
ARG COMPOSE_VERSION
ARG COMPOSE_SHA256
LABEL org.opencontainers.image.source="https://github.com/kalpak44/workspaced-ai" \
      io.workspaced.opencode.version="${OPENCODE_VERSION}" \
      io.workspaced.npm.version="${NPM_VERSION}" \
      io.workspaced.pip.version="${PIP_VERSION}" \
      io.workspaced.yq.version="${YQ_VERSION}" \
      io.workspaced.docker.version="${DOCKER_VERSION}" \
      io.workspaced.buildx.version="${BUILDX_VERSION}" \
      io.workspaced.compose.version="${COMPOSE_VERSION}"

# The agent's own tools: git and ripgrep, which opencode would otherwise download at run
# time into a home that does not survive the pod, curl, and a shell for its bash tool.
# tini reaps the processes that tool leaves behind. Node.js and npm run MCP servers started
# with npx; nodejs-current is Alpine's Node 26, the active LTS line, where nodejs is still 24.
# Python, uv (which runs Python MCP servers with uvx), jq and yq, make, an editor, an SSH
# client for git, SQLite and the usual archive and file tools come with the image; anything
# else, the agent installs itself with apk (see apk.sh), into the persistent home.
# zlib arrives with the alpine:3.24 base as 1.3.2-r1, which carries CVE-2026-4738, and the
# base busybox packages arrive as 1.37.0-r31, which carry CVE-2026-140044. The same branch
# publishes 1.4-r0 and 1.37.0-r32, but apk add leaves an already-installed base package
# alone, so ask for those upgrades explicitly instead of relying on the base image to move.
# tzdata lets every tool convert between the UTC clock and the user's time zone; without it
# a zone name silently reads as UTC, and Python cannot load one at all.
# The Docker CLI, buildx and compose talk to the VM's rootless Docker through DOCKER_HOST, so
# the agent builds and runs containers without ever reaching the system daemon. All three are
# installed from their upstream releases below, because Alpine 3.24 ships older builds.
RUN apk add --no-cache --upgrade zlib busybox busybox-binsh ssl_client bash ca-certificates curl git libgcc libstdc++ nodejs-current ripgrep tini \
      file jq make nano openssh-client py3-pip python3 sqlite tree tzdata uv zip \
 && curl -fsSL -o /tmp/yq \
      "https://github.com/mikefarah/yq/releases/download/v${YQ_VERSION}/yq_linux_amd64" \
 && echo "${YQ_SHA256}  /tmp/yq" | sha256sum -c - \
 && install -m 0755 /tmp/yq /usr/local/bin/yq \
 && curl -fsSL -o /tmp/docker.tgz \
      "https://download.docker.com/linux/static/stable/x86_64/docker-${DOCKER_VERSION}.tgz" \
 && echo "${DOCKER_SHA256}  /tmp/docker.tgz" | sha256sum -c - \
 && tar -xzf /tmp/docker.tgz -C /tmp \
 && install -m 0755 /tmp/docker/docker /usr/local/bin/docker \
 && docker --version | grep -q "Docker version ${DOCKER_VERSION}," \
 && curl -fsSL -o /tmp/docker-buildx \
      "https://github.com/docker/buildx/releases/download/v${BUILDX_VERSION}/buildx-v${BUILDX_VERSION}.linux-amd64" \
 && echo "${BUILDX_SHA256}  /tmp/docker-buildx" | sha256sum -c - \
 && mkdir -p /usr/libexec/docker/cli-plugins \
 && install -m 0755 /tmp/docker-buildx /usr/libexec/docker/cli-plugins/docker-buildx \
 && curl -fsSL -o /tmp/docker-compose \
      "https://github.com/docker/compose/releases/download/v${COMPOSE_VERSION}/docker-compose-linux-x86_64" \
 && echo "${COMPOSE_SHA256}  /tmp/docker-compose" | sha256sum -c - \
 && install -m 0755 /tmp/docker-compose /usr/libexec/docker/cli-plugins/docker-compose \
 && curl -fsSL -o /tmp/npm.tgz \
      "https://registry.npmjs.org/npm/-/npm-${NPM_VERSION}.tgz" \
 && echo "${NPM_SHA512}  /tmp/npm.tgz" | sha512sum -c - \
 && mkdir -p /usr/local/lib/node_modules/npm \
 && tar -xzf /tmp/npm.tgz -C /usr/local/lib/node_modules/npm --strip-components=1 \
 && ln -sf ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
 && ln -sf ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
 && curl -fsSL -o "/tmp/pip-${PIP_VERSION}-py3-none-any.whl" \
      "https://files.pythonhosted.org/packages/62/36/a3aed958d60531cb442b7ab4596cda7b3621cfb916f8ae1d6769795c7dc1/pip-${PIP_VERSION}-py3-none-any.whl" \
 && echo "${PIP_SHA256}  /tmp/pip-${PIP_VERSION}-py3-none-any.whl" | sha256sum -c - \
 && python3 -m pip install --no-cache-dir --no-deps --break-system-packages --root-user-action=ignore --upgrade "/tmp/pip-${PIP_VERSION}-py3-none-any.whl" \
 && python3 -m pip --version | grep -q "pip ${PIP_VERSION}" \
 && rm -r /tmp/npm.tgz "/tmp/pip-${PIP_VERSION}-py3-none-any.whl" /tmp/yq /tmp/docker.tgz /tmp/docker /tmp/docker-buildx /tmp/docker-compose /usr/local/lib/node_modules/npm/docs /usr/local/lib/node_modules/npm/man \
 && adduser -D -u 1000 -h /home/workspace workspace \
 && rm /var/log/apk.log

COPY --from=fetch /opencode /usr/local/bin/opencode
# Only non-secret templates are baked in. The root is read-only and OpenCode writes
# into config directories, so startup reconstructs one managed config in /tmp. Never
# copy these defaults into the home as well: that loads instructions/policies twice.
COPY --from=config /usr/share/harness/opencode/ /usr/share/harness/opencode/
RUN ln -s /tmp/workspaced-opencode /etc/opencode
# What every agent is told: system.md, the guide to this container, which OpenCode reads from
# here, read-only; and defaults/, the user's starting instructions, which start.sh copies into
# the home on the first start, where the user and the agent can change them.
COPY instructions/ /usr/share/harness/instructions/
COPY start.sh /usr/local/bin/start-harness
COPY services.sh /usr/local/bin/start-services
# Ahead of /sbin/apk on PATH, so a plain `apk add` installs into the home without root.
COPY apk.sh /usr/local/bin/apk
# The clock is UTC and the user's is USER_TIMEZONE: `now` shows both, and `task` writes the
# scheduled task files with the time checked against both, so neither is computed by hand.
COPY --chmod=0755 now.py /usr/local/bin/now
COPY --chmod=0755 task.py /usr/local/bin/task
# Opens and closes ports on the VM's firewall, through the app.
COPY --chmod=0755 firewall.sh /usr/local/bin/firewall
# Lists the user's own domains that reach the workspace, from a file the app keeps current.
COPY --chmod=0755 domains.sh /usr/local/bin/domains
# The musl loader looks in the image's library folders first, then in the home's package
# root, so a program installed there finds its libraries and the image's own are never
# shadowed by them.
RUN printf '%s\n' /lib /usr/local/lib /usr/lib \
      /home/workspace/.local/alpine/lib /home/workspace/.local/alpine/usr/lib \
      > /etc/ld-musl-x86_64.path
COPY terminal.sh /etc/profile.d/workspaced-terminal.sh

# The root filesystem is read-only and only the home survives a restart, so a global npm
# install goes into the home, and what it installs is on PATH. terminal.sh restores this PATH
# for login shells, whose /etc/profile resets it.
# pip and uv install into the home too; pip is told Alpine's own Python may take user packages.
# The home's apk root comes after the image's folders on PATH, so the image's tools win.
ENV HOME=/home/workspace TERM=xterm-256color COLORTERM=truecolor \
    NPM_CONFIG_PREFIX=/home/workspace/.local \
    PIP_USER=1 PIP_BREAK_SYSTEM_PACKAGES=1 PYTHONUSERBASE=/home/workspace/.local \
    UV_TOOL_BIN_DIR=/home/workspace/.local/bin \
    PATH=/home/workspace/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/home/workspace/.local/alpine/usr/bin:/home/workspace/.local/alpine/bin:/home/workspace/.local/alpine/usr/sbin

USER 1000
WORKDIR /home/workspace
EXPOSE 4096
ENTRYPOINT ["/sbin/tini", "--"]
CMD ["start-harness"]
