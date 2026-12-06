ARG BUILD_FROM
FROM ${BUILD_FROM}
ARG COMPANION_VERSION
# The companion from the release with the same version, checked against the release's SHA256SUMS.
RUN apk add --no-cache openssl curl \
 && cd /tmp \
 && base=https://github.com/tylerhardy/family-home-tv/releases/download/v${COMPANION_VERSION} \
 && curl -fsSLO "$base/family-home-tv-companion-v${COMPANION_VERSION}.zip" \
 && curl -fsSLO "$base/SHA256SUMS" \
 && grep " family-home-tv-companion-v${COMPANION_VERSION}.zip\$" SHA256SUMS | sha256sum -c - \
 && mkdir /app && cd /app && unzip -q /tmp/family-home-tv-companion-v${COMPANION_VERSION}.zip \
 && rm -f /tmp/*.zip /tmp/SHA256SUMS
COPY run.py /run.py
CMD ["python3", "/run.py"]
