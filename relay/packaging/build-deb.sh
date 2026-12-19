#!/usr/bin/env bash
# Crea polis-puente_<versión>_<arquitectura>.deb con su propio Java (no hace falta instalar Java).
# Uso (desde la raíz del repositorio, tras ./gradlew :relay:installDist): relay/packaging/build-deb.sh 0.16.0
set -euo pipefail
VERSION="$1"
ARCH="$(dpkg --print-architecture)"
SRC=relay/build/install/polis-puente
OUT="polis-puente_${VERSION}_${ARCH}.deb"
ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT

mkdir -p "$ROOT/opt/polis-puente" "$ROOT/lib/systemd/system" "$ROOT/etc/default" "$ROOT/DEBIAN"
cp -r "$SRC/bin" "$SRC/lib" "$ROOT/opt/polis-puente/"

# Java mínimo, solo con los módulos que usa el puente.
MODULES="$(jdeps --ignore-missing-deps --multi-release 17 --print-module-deps --class-path "$SRC/lib/*" "$SRC"/lib/polis-puente*.jar 2>/dev/null || true)"
MODULES="${MODULES:-java.base}"
MODULES="$MODULES,java.logging,java.management,java.naming,jdk.unsupported,jdk.crypto.ec"
jlink --add-modules "$MODULES" --strip-debug --no-man-pages --no-header-files --compress=2 --output "$ROOT/opt/polis-puente/runtime"

install -m 644 relay/packaging/polis-puente.service "$ROOT/lib/systemd/system/polis-puente.service"
install -m 644 relay/packaging/polis-puente.default "$ROOT/etc/default/polis-puente"
install -m 755 relay/packaging/postinst "$ROOT/DEBIAN/postinst"
install -m 755 relay/packaging/prerm "$ROOT/DEBIAN/prerm"
install -m 755 relay/packaging/postrm "$ROOT/DEBIAN/postrm"
echo "/etc/default/polis-puente" > "$ROOT/DEBIAN/conffiles"
SIZE="$(du -sk "$ROOT/opt" | cut -f1)"
cat > "$ROOT/DEBIAN/control" <<CTRL
Package: polis-puente
Version: ${VERSION}
Architecture: ${ARCH}
Maintainer: Polis <https://github.com/kosecanet/Polis>
Installed-Size: ${SIZE}
Depends: systemd
Section: net
Priority: optional
Homepage: https://github.com/kosecanet/Polis
Description: Puente de Polis entre el navegador y el móvil
 Une la web de Polis (en el navegador) con la app del móvil y reenvía los
 datos, cifrados de punta a punta: el puente no puede leerlos. No guarda
 nada en disco ni escribe registros. Incluye su propio Java.
CTRL
dpkg-deb --root-owner-group --build "$ROOT" "$OUT"
echo "$OUT"
