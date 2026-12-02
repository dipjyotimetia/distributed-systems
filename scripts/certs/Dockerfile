# Image for the `certs-init` Compose service: openssl baked in so the dev CA step needs no
# network at run time. Base tag matches the other Alpine images in this repo (digest not pinned).
FROM alpine:3.24.4
RUN apk add --no-cache openssl
COPY dev-ca.sh /usr/local/bin/dev-ca.sh
ENTRYPOINT ["sh", "/usr/local/bin/dev-ca.sh"]
CMD ["/certs", "/ca-private"]
