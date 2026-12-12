# The tools the deploy step runs with: docker (to build and push the images), helm and kubectl.
FROM docker:29.10.2-cli@sha256:04cbc2724f4e80bad1647a05ba727c85e1dc6f48a75022438d5865a593109798

ARG TARGETARCH
ARG HELM_VERSION=4.3.3
ARG HELM_SHA256_AMD64=6cdf79e68da335e67f615c89c9ff090ff4733dbfef5ee8fd5f93ffbdd7460656
ARG HELM_SHA256_ARM64=4df87b2eb63600185b960efb3eb16524e4cc50a0165555943639fae4ca462637
ARG KUBECTL_VERSION=1.37.4
ARG KUBECTL_SHA256_AMD64=dbb78632a3ce9f64c5dbe98bf4200d3063ef67f806745cdf95caf0e1497f4ca8
ARG KUBECTL_SHA256_ARM64=266da77a984d697e61062c7e37ddfee81b95804913ea7e564a9188a04784d871

RUN apk add --no-cache bash curl openssl apache2-utils jq

RUN set -eu; \
    case "$TARGETARCH" in \
        amd64) helm_sha=$HELM_SHA256_AMD64; kubectl_sha=$KUBECTL_SHA256_AMD64 ;; \
        arm64) helm_sha=$HELM_SHA256_ARM64; kubectl_sha=$KUBECTL_SHA256_ARM64 ;; \
        *) echo "no checksums for $TARGETARCH" >&2; exit 1 ;; \
    esac; \
    curl -fsSLo /tmp/helm.tgz "https://get.helm.sh/helm-v$HELM_VERSION-linux-$TARGETARCH.tar.gz"; \
    echo "$helm_sha  /tmp/helm.tgz" | sha256sum -c -; \
    tar -xzf /tmp/helm.tgz -C /tmp; \
    install -m 755 "/tmp/linux-$TARGETARCH/helm" /usr/local/bin/helm; \
    curl -fsSLo /usr/local/bin/kubectl "https://dl.k8s.io/release/v$KUBECTL_VERSION/bin/linux/$TARGETARCH/kubectl"; \
    echo "$kubectl_sha  /usr/local/bin/kubectl" | sha256sum -c -; \
    chmod 755 /usr/local/bin/kubectl; \
    rm -rf /tmp/helm.tgz "/tmp/linux-$TARGETARCH"

ENTRYPOINT ["bash"]
