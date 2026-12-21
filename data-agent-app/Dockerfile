FROM eclipse-temurin:17-jre
WORKDIR /opt/agent
COPY data-agent-app/target/data-agent-app-*.jar app.jar
COPY examples/ examples/
COPY prompts/ prompts/
USER 10001:10001
ENV SERVER_ADDRESS=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["java","-jar","app.jar"]
