FROM golang:1.24.2-bookworm AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -o /out/gh-token-minter .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/gh-token-minter /usr/local/bin/gh-token-minter
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/gh-token-minter"]
