# Puente de Polis. Construir desde la raíz del repositorio:
#   docker build -f relay/Dockerfile -t polis-puente .
FROM gradle:8.14-jdk17 AS build
WORKDIR /src
COPY . .
RUN gradle --no-daemon :relay:installDist

FROM eclipse-temurin:17-jre
RUN useradd -r -u 10001 polis
COPY --from=build /src/relay/build/install/polis-puente /opt/polis-puente
USER polis
ENV POLIS_PUENTE_PUERTO=8787 POLIS_PUENTE_DIRECCION=0.0.0.0
EXPOSE 8787
ENTRYPOINT ["/opt/polis-puente/bin/polis-puente"]
