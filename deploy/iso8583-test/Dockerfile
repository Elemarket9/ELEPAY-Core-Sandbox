# Isolated lab fixture, never copied into the production ELEPAY image.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /lab
COPY src/main/java/com/elepay/rails/iso8583/Iso8583Codec.java ./
COPY src/main/java/com/elepay/rails/iso8583/BankProfile.java ./
COPY src/test/java/com/elepay/rails/iso8583/BankFixture.java ./
COPY src/test/java/com/elepay/rails/iso8583/LocalSwitchFixture.java ./
RUN javac -d /classes *.java
FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
COPY --from=build /classes /classes
USER 10001:10001
EXPOSE 9583
ENTRYPOINT ["java","-cp","/classes","com.elepay.rails.iso8583.LocalSwitchFixture"]
