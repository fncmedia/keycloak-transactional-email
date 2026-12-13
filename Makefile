.PHONY: dev start stop restart logs clean package image push-image

# Build the JAR and start all services in the foreground.
dev: package
	docker compose up --force-recreate

# Build the JAR and start all services detached (background).
start: package
	docker compose up --force-recreate -d
	@echo ""
	@echo "  Admin UI  → http://localhost:8080/auth/admin  (admin / admin)"
	@echo "  Mailhog   → http://localhost:8025"
	@echo ""
	@echo "Run 'make logs' to tail Keycloak output."

# Stop and remove containers (keeps volumes).
stop:
	docker compose down

# Stop, rebuild the JAR, and restart.
restart: stop dev

# Tail Keycloak logs.
logs:
	docker compose logs -f keycloak

# Stop containers, remove volumes, and clean Maven build output.
clean:
	docker compose down -v
	mvn clean

# Build the extension JAR without running tests.
package:
	mvn package -DskipTests

# --- Provider-Image fuer den Kubernetes-Betrieb ---------------------------
# Der Tag wird aus der keycloak.version im Pom abgeleitet, damit Baudependenz
# und Ziel-Laufzeit nicht auseinanderlaufen koennen.

REGISTRY      ?= 192.168.10.33:32000
IMAGE         ?= $(REGISTRY)/mymovement-keycloak-transactional-email
IMAGE_VERSION ?= 0.1.1
KC_VERSION     = $(shell mvn -q -DforceStdout help:evaluate -Dexpression=keycloak.version)
IMAGE_TAG      = $(IMAGE):$(IMAGE_VERSION)-kc$(KC_VERSION)

# Baut das Image fuer linux/amd64 (Zielcluster) aus dem zuvor gebauten JAR.
image: package
	docker buildx build --platform=linux/amd64 \
	  -f docker/provider-image.Dockerfile \
	  -t $(IMAGE_TAG) .
	@echo "gebaut: $(IMAGE_TAG)"

# Baut und schiebt in die interne Registry.
push-image: image
	docker push $(IMAGE_TAG)
	@echo "gepusht: $(IMAGE_TAG)"
