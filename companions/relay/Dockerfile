FROM golang:1.27.3-alpine AS build
# Repository-root context: preserve the relative location of the same ICD
# fixtures consumed by the Kotlin and internal/controlcontract tests.
WORKDIR /src/companions/relay
COPY companions/relay/go.mod companions/relay/go.sum ./
RUN go mod download
COPY companions/relay/*.go companions/relay/*.sql ./
COPY companions/relay/internal/ ./internal/
COPY companions/relay/cmd/ ./cmd/
COPY companions/relay/web/ ./web/
COPY docs/mika-v1.2/fixtures/*.tsv /src/docs/mika-v1.2/fixtures/
RUN go test ./... \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/mika-relay . \
    && mkdir -p /out/data && chown 10001:10001 /out/data
USER 10001:10001
RUN /out/mika-relay -init-owner-key -owner-key-file /out/data/build-check-key \
    && rm /out/data/build-check-key

FROM caddy:2.11.7-alpine AS caddy-check
ENV MIKA_DOMAIN=mika.example.com
COPY companions/relay/Caddyfile /etc/caddy/Caddyfile
RUN caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile

FROM scratch
COPY --from=build /out/mika-relay /mika-relay
COPY --from=build --chown=10001:10001 /out/data /data
COPY companions/relay/LICENSE.coder-websocket.txt /licenses/coder-websocket.txt
COPY companions/relay/LICENSE companions/relay/NOTICE /licenses/
USER 10001:10001
VOLUME ["/data"]
EXPOSE 8787
ENTRYPOINT ["/mika-relay"]
