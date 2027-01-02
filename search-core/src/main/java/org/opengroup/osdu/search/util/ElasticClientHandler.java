/*
 *  Copyright 2017-2019 © Schlumberger
 *  Copyright 2020-2024 Google LLC
 *  Copyright 2020-2024 EPAM Systems, Inc
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.opengroup.osdu.search.util;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import java.io.Closeable;
import java.io.IOException;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.opengroup.osdu.core.common.model.http.AppException;
import org.opengroup.osdu.core.common.model.indexer.IElasticSettingService;
import org.opengroup.osdu.core.common.model.search.ClusterSettings;
import org.opengroup.osdu.core.common.model.tenant.TenantInfo;
import org.opengroup.osdu.search.cache.ElasticsearchClientCache;
import org.opengroup.osdu.search.config.SearchConfigurationProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ElasticClientHandler implements Closeable {

  // Elastic cluster Rest client settings
  private static final int CLOUD_REST_CLIENT_PORT = 9243;
  private static final int REST_CLIENT_CONNECT_TIMEOUT = 60000;
  private static final int REST_CLIENT_SOCKET_TIMEOUT = 60000;
  private static final int REST_CLIENT_CONNECTION_KEEPALIVE_SECONDS = 60;

  @Value("#{new Boolean('${security.https.certificate.trust:false}')}")
  private Boolean isSecurityHttpsCertificateTrust;

  @Autowired private IElasticSettingService elasticSettingService;
  @Autowired private ElasticsearchClientCache clientCache;
  @Autowired private SearchConfigurationProperties searchConfigurationProperties;
  @Autowired private TenantInfo tenantInfo;

  public ElasticsearchClient getOrCreateRestClient() {
    String partitionId = tenantInfo.getDataPartitionId();
    return getOrCreateRestClient(partitionId);
  }
  
  /**
   * Thread-safe method to get or create a REST client for a specific partition.
   * This method prevents race conditions by using atomic computeIfAbsent operation.
   * 
   * @param partitionId The partition ID to get or create a client for
   * @return The Elasticsearch client for the partition
   */
  public ElasticsearchClient getOrCreateRestClient(String partitionId) {
    if (partitionId == null || partitionId.trim().isEmpty()) {
      throw new IllegalArgumentException("Partition ID cannot be null or empty");
    }
    
    // Use atomic computeIfAbsent to prevent race conditions
    // This ensures only one thread creates the client for each partition
    return clientCache.computeIfAbsent(partitionId, pid -> {
      log.info("Creating new ElasticsearchClient for partition: {}", pid);
      try {
        ClusterSettings clusterSettings = elasticSettingService.getElasticClusterInformationForPartition(pid);
        return getCloudRestClient(clusterSettings);
      } catch (Exception e) {
        log.error("Failed to create ElasticsearchClient for partition: {}", pid, e);
        throw e; // Re-throw to prevent caching of null values
      }
    });
  }

    /**
     * Create a new uncached ElasticsearchClient with the give settings
     *
     * @deprecated This method creates uncached clients that can cause memory leaks if not properly closed.
     * Use {@link #getOrCreateRestClient(String)} instead for cached clients.
     * Only use this method if you have a specific need for an uncached client, and you
     * guarantee proper cleanup by closing the client after use.
     * @param clusterSettings The cluster settings to use
     * @return A new uncached ElasticsearchClient instance (caller must close it)
     */
  @Deprecated
  public ElasticsearchClient createRestClient(final ClusterSettings clusterSettings) {
    return getCloudRestClient(clusterSettings);
  }

  private ElasticsearchClient getCloudRestClient(final ClusterSettings clusterSettings) {

    String cluster = null;
    String host = null;
    int port = CLOUD_REST_CLIENT_PORT;
    String protocolScheme = "https";
    String tls = "true";
    Rest5Client restClient = null;

    try {
      cluster = clusterSettings.getHost();
      host = clusterSettings.getHost();
      port = clusterSettings.getPort();
      if (!clusterSettings.isHttps()) {
        protocolScheme = "http";
      }

      if (!clusterSettings.isTls()) {
        tls = "false";
      }
      String basicEncoded =
          Base64.getEncoder().encodeToString(clusterSettings.getUserNameAndPassword().getBytes());
      String basicAuthenticationHeaderVal = String.format("Basic %s", basicEncoded);

      Rest5ClientBuilder builder =
          createClientBuilder(host, basicAuthenticationHeaderVal, port, protocolScheme, tls);

      restClient = builder.build();

      JsonFactory factory = JsonFactory.builder()
           .streamReadConstraints(StreamReadConstraints.builder()
                 .maxDocumentLength(
                         searchConfigurationProperties.getElasticMaxResponseSizeMb() * 1024 * 1024
                 ).build()
           ).build();

      ObjectMapper objectMapper = new ObjectMapper(factory);
      JacksonJsonpMapper mapper = new JacksonJsonpMapper(objectMapper);

      Rest5ClientTransport transport =
          new Rest5ClientTransport(restClient, mapper);

      return new ElasticsearchClient(transport);
    } catch (AppException e) {
      log.error("AppException while creating ElasticsearchClient. Cleaning up resources.", e);
      closeRestClient(restClient);
      throw e;
    } catch (Exception e) {
      log.error("Exception while creating ElasticsearchClient. Cleaning up resources.", e);
      closeRestClient(restClient);
      throw new AppException(
          HttpStatus.INTERNAL_SERVER_ERROR.value(),
          "search client error",
          "error creating search client",
          String.format(
              "Elastic client connection params, cluster: %s, host: %s, port: %s",
              cluster, host, port),
          e);
    }
  }

  protected Rest5ClientBuilder createClientBuilder(
      String host,
      String basicAuthenticationHeaderVal,
      int port,
      String protocolScheme,
      String tls) {

    Rest5ClientBuilder builder = Rest5Client.builder(new HttpHost(protocolScheme, host, port));
    builder.setRequestConfigCallback(
        requestConfigBuilder ->
            requestConfigBuilder
                .setConnectTimeout(REST_CLIENT_CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
                .setResponseTimeout(REST_CLIENT_SOCKET_TIMEOUT, TimeUnit.MILLISECONDS));
    builder.setConnectionConfigCallback(
        connectionConfig ->
            connectionConfig
                .setConnectTimeout(REST_CLIENT_CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
                .setTimeToLive(REST_CLIENT_CONNECTION_KEEPALIVE_SECONDS, TimeUnit.SECONDS));

    Header[] defaultHeaders =
        new Header[] {
          new BasicHeader("client.transport.nodes_sampler_interval", "30s"),
          new BasicHeader("client.transport.ping_timeout", "30s"),
          new BasicHeader("client.transport.sniff", "false"),
          new BasicHeader("request.headers.X-Found-Cluster", host),
          new BasicHeader("cluster.name", host),
          new BasicHeader("xpack.security.transport.ssl.enabled", tls),
          new BasicHeader("Authorization", basicAuthenticationHeaderVal),
        };
    log.debug(
        String.format(
            "Elastic client connection uses protocolScheme = %s with a flag "
                + "'security.https.certificate.trust' = %s",
            protocolScheme, isSecurityHttpsCertificateTrust));
    if ("https".equals(protocolScheme) && Boolean.TRUE.equals(isSecurityHttpsCertificateTrust)) {
      log.debug("Elastic client connection uses a self-signed trust strategy");
      SSLContext sslContext = createSSLContext();
      builder.setSSLContext(sslContext);
      builder.setConnectionManagerCallback(
          connectionManager ->
              connectionManager.setTlsStrategy(
                  new DefaultClientTlsStrategy(sslContext, NoopHostnameVerifier.INSTANCE)));
    }

    builder.setDefaultHeaders(defaultHeaders);
    return builder;
  }

  private SSLContext createSSLContext() {
    try {
      return SSLContextBuilder.create()
          .loadTrustMaterial((chain, authType) -> chain.length == 1)
          .build();
    } catch (NoSuchAlgorithmException | KeyStoreException | KeyManagementException e) {
      log.error(e.getMessage());
    }
    return null;
  }

  private void closeRestClient(Rest5Client restClient) {
      if (restClient != null) {
          try {
              restClient.close();
              log.debug("Closed RestClient during error cleanup");
          } catch (IOException e) {
              log.error("Failed to close RestClient during error cleanup", e);
          }
      }
  }

  public Boolean isSecurityHttpsCertificateTrust() {
    return isSecurityHttpsCertificateTrust;
  }

  public void setSecurityHttpsCertificateTrust(Boolean isSecurityHttpsCertificateTrust) {
    this.isSecurityHttpsCertificateTrust = isSecurityHttpsCertificateTrust;
  }

  /**
   * Clears all cached clients. Should be used with caution in production.
   */
  public void clearAllClients() {
    log.info("Clearing all cached Elasticsearch clients");
    clientCache.clearAll();
  }

  @Override
  public void close() throws IOException {
    log.info("Closing ElasticClientHandler and clearing all cached clients");
    clearAllClients();
  }
}
