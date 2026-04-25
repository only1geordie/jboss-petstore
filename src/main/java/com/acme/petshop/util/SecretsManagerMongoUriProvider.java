package com.acme.petshop.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

import java.util.Objects;

/**
 * Resolves the DocumentDB / MongoDB connection string from AWS Secrets Manager.
 *
 * Naming convention (Mongo → DocumentDB Migration Guide, "IAM + secrets"):
 *   docdb/order-service/{env}
 *
 * Secret payload shape (JSON):
 *   { "uri": "mongodb://<user>:<pwd>@<host>:27017/<db>?tls=true&retryWrites=false" }
 *
 * No DSNs, no credentials in source. Rotation is owned by the platform-team
 * Lambda (Security & IAM Policy).
 */
public final class SecretsManagerMongoUriProvider {

    private static final Logger LOG = LoggerFactory.getLogger(SecretsManagerMongoUriProvider.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SecretsManagerClient client;
    private final String secretId;

    public SecretsManagerMongoUriProvider(final SecretsManagerClient client, final String secretId) {
        this.client = Objects.requireNonNull(client, "client");
        this.secretId = Objects.requireNonNull(secretId, "secretId");
    }

    /**
     * Build the secret id from the standard naming convention. Caller passes
     * the environment ({@code dev|staging|prod}) via {@code APP_ENV}.
     */
    public static String secretIdFor(final String env) {
        Objects.requireNonNull(env, "env");
        return "docdb/order-service/" + env;
    }

    /** Fetches the secret and returns the {@code uri} field. */
    public String resolveUri() {
        final GetSecretValueRequest req = GetSecretValueRequest.builder()
                .secretId(secretId)
                .build();
        final GetSecretValueResponse resp = client.getSecretValue(req);
        final String secretString = resp.secretString();
        if (secretString == null || secretString.isEmpty()) {
            throw new IllegalStateException("secret " + secretId + " has no SecretString");
        }
        try {
            final JsonNode root = MAPPER.readTree(secretString);
            final JsonNode uriNode = root.get("uri");
            if (uriNode == null || !uriNode.isTextual()) {
                throw new IllegalStateException("secret " + secretId + " missing 'uri' field");
            }
            LOG.info("{\"event\":\"docdb_secret_resolved\",\"secret_id\":\"" + secretId + "\"}");
            return uriNode.asText();
        } catch (final java.io.IOException e) {
            throw new IllegalStateException("secret " + secretId + " is not valid JSON", e);
        }
    }
}
