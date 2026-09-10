# Traegt ausschliesslich das gebaute JAR. Der Keycloak-Pod holt es sich in einem
# initContainer aus /dist und legt es nach /opt/keycloak/providers.
#
# Der Tag MUSS die Keycloak-Version nennen, gegen die gebaut wurde
# (0.1.0-kc<KC_VERSION>, siehe "make image"). Die Extension erweitert
# FreeMarkerEmailTemplateProvider aus server-spi-private — interne API, die
# zwischen Minor-Versionen wandert. Passt der Tag nicht zur laufenden
# Keycloak-Version, scheitert das Klassenladen erst auf dem Versandpfad, also
# genau dann, wenn jemand sein Passwort zuruecksetzen will.
FROM busybox:1.36.1-glibc

COPY target/keycloak-transactional-email.jar /dist/keycloak-transactional-email.jar
