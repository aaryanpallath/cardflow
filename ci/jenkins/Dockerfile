# Local Jenkins controller with the tools the pipeline needs. For local verification only:
# it runs as root so it can use the host Docker socket.
FROM docker:27-cli AS dockercli
FROM hashicorp/terraform:1.10 AS tf

FROM jenkins/jenkins:lts-jdk21
USER root
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=tf /bin/terraform /usr/local/bin/terraform
ARG TARGETARCH
RUN curl -fsSLo /usr/local/bin/kind "https://kind.sigs.k8s.io/dl/v0.33.0/kind-linux-${TARGETARCH}" \
 && curl -fsSLo /usr/local/bin/kubectl "https://dl.k8s.io/release/v1.37.0/bin/linux/${TARGETARCH}/kubectl" \
 && chmod +x /usr/local/bin/kind /usr/local/bin/kubectl
RUN jenkins-plugin-cli --plugins workflow-aggregator git junit configuration-as-code job-dsl
COPY casc.yaml /usr/share/jenkins/casc.yaml
ENV CASC_JENKINS_CONFIG=/usr/share/jenkins/casc.yaml \
    JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Dhudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT=true"
