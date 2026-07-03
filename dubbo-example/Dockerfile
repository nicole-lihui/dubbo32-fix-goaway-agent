FROM eclipse-temurin:11-jre-jammy

WORKDIR /app

COPY provider/target/dubbo-example-provider-*.jar provider.jar
COPY consumer/target/dubbo-example-consumer-*.jar consumer.jar
COPY docker-entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

EXPOSE 50051 8080 8081

# Agent is optional — set JAVA_TOOL_OPTIONS in K8s when needed.
ENTRYPOINT ["/entrypoint.sh"]
CMD ["provider"]
