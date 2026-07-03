REGISTRY      ?= nicolelihui
VERSION       ?= v0.2
VERSION_AGENT ?= v0.2
PLATFORM      ?= linux/amd64,linux/arm64
AGENT_JAR     := ../target/dubbo32-fix-goaway-agent-1.0.0.jar

IMAGE_DUBBO := $(REGISTRY)/demo-dubbo:$(VERSION)
IMAGE_AGENT := $(REGISTRY)/demo-dubbo-agent:$(VERSION_AGENT)

.PHONY: all build build-agent build-example image image-agent clean

# ── Maven（从 dubbo-example 根目录构建，确保 parent/BOM 生效）──────────────────
build-agent:
	cd .. && mvn clean package -q -DskipTests

build-example:
	mvn clean package -pl provider,consumer -am -q -DskipTests

build: build-example

# ── Docker buildx (multi-arch, push) ───────────────────────────────────────────
image: build-example
	docker buildx build -t $(IMAGE_DUBBO) \
		--platform $(PLATFORM) --push .

image-agent: build-agent
	cp $(AGENT_JAR) agent/dubbo32-fix-goaway-agent-1.0.0.jar
	docker buildx build -t $(IMAGE_AGENT) \
		--platform $(PLATFORM) --push agent/
	rm -f agent/dubbo32-fix-goaway-agent-1.0.0.jar

all: image

# ── Cleanup ────────────────────────────────────────────────────────────────────
clean:
	cd .. && mvn clean -q
	mvn clean -q
	rm -f agent/dubbo32-fix-goaway-agent-1.0.0.jar
