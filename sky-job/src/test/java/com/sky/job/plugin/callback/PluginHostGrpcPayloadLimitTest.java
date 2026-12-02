package com.sky.job.plugin.callback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sky.job.notification.NotificationService;
import com.sky.job.plugin.security.PluginCapability;
import com.sky.job.plugin.security.PluginRuntimeTokenRegistry;
import com.sky.job.plugin.storage.PluginAccountStore;
import com.sky.job.plugin.storage.PluginConfigStore;
import com.sky.job.plugin.storage.PluginDataStore;
import com.sky.job.plugin.storage.PluginLogStore;
import com.sky.job.plugin.storage.PluginPayloadValidator;
import com.sky.job.system.DynamicNotificationSettings;
import com.sky.job.system.DynamicPluginStorageSettings;
import com.sky.plugin.protocol.AccountRequest;
import com.sky.plugin.protocol.ConfigRequest;
import com.sky.plugin.protocol.PluginDataRequest;
import com.sky.plugin.protocol.PluginHostServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.MetadataUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PluginHostGrpcPayloadLimitTest {
    private final DynamicPluginStorageSettings settings = mock(DynamicPluginStorageSettings.class);
    private final PluginDataStore dataStore = mock(PluginDataStore.class);
    private final PluginConfigStore configStore = mock(PluginConfigStore.class);
    private final PluginAccountStore accountStore = mock(PluginAccountStore.class);
    private Server server;
    private ManagedChannel channel;
    private PluginHostServiceGrpc.PluginHostServiceBlockingStub host;

    @BeforeEach
    void startServer() throws Exception {
        when(settings.maxDataJsonBytes()).thenReturn(24);
        when(settings.maxConfigJsonBytes()).thenReturn(24);
        when(settings.maxAccountJsonBytes()).thenReturn(24);
        PluginCallbackService callbacks = new PluginCallbackService(
                configStore, accountStore, dataStore,
                new PluginPayloadValidator(new ObjectMapper(), settings),
                mock(PluginLogStore.class), new ObjectMapper(),
                mock(NotificationService.class), mock(DynamicNotificationSettings.class),
                mock(PluginServiceCallCoordinator.class)
        );
        PluginRuntimeTokenRegistry tokens = new PluginRuntimeTokenRegistry();
        String token = tokens.register("installation", "demo", "runner", 1L, 2L,
                Set.of(PluginCapability.TASK, PluginCapability.CONFIG, PluginCapability.ACCOUNT),
                Duration.ofMinutes(1));
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(ServerInterceptors.intercept(new PluginHostGrpcService(callbacks),
                        new PluginGrpcAuthInterceptor(tokens)))
                .build().start();
        channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        Metadata headers = new Metadata();
        headers.put(PluginGrpcAuthInterceptor.AUTHORIZATION, "Bearer " + token);
        headers.put(PluginGrpcAuthInterceptor.PLUGIN_ID, "demo");
        headers.put(PluginGrpcAuthInterceptor.INSTANCE_ID, "runner");
        host = PluginHostServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void stopServer() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"data", "config", "account"})
    void oversizedJsonReturnsUtf8SizeLimitAndSettingWithoutWriting(String target) {
        String json = "{\"text\":\"" + "中".repeat(8) + "\"}";
        assertThat(json.length()).isLessThan(24);

        assertThatThrownBy(() -> writeJson(target, json))
                .isInstanceOfSatisfying(StatusRuntimeException.class, exception -> {
                    assertThat(exception.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
                    assertThat(exception.getStatus().getDescription())
                            .isEqualTo("JSON payload is too large: UTF-8 size 35 bytes exceeds limit 24 bytes "
                                    + "(setting: sky.plugin.storage.max-" + target + "-json-bytes)");
                    assertThat(exception.getStatus().getDescription()).doesNotContain("中");
                });
        verifyNoInteractions(dataStore, configStore, accountStore);
    }

    @Test
    void jsonAtExactByteLimitIsSaved() {
        String json = "{\"text\":\"中\"}";
        when(settings.maxDataJsonBytes()).thenReturn(json.getBytes(StandardCharsets.UTF_8).length);

        var response = host.putData(dataRequest(json));

        assertThat(response.getSuccess()).isTrue();
        assertThat(response.getDataJson()).isEqualTo(json);
        verify(dataStore).upsert("installation", "runs", "last", json);
    }

    @Test
    void jsonThatExceedsLimitAfterNormalizationAlsoReturnsSizeDetails() {
        when(settings.maxDataJsonBytes()).thenReturn(3);

        assertThatThrownBy(() -> host.putData(dataRequest("1e9")))
                .isInstanceOfSatisfying(StatusRuntimeException.class, exception -> {
                    assertThat(exception.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
                    assertThat(exception.getStatus().getDescription())
                            .contains("UTF-8 size 5 bytes", "limit 3 bytes");
                });
        verifyNoInteractions(dataStore);
    }

    @Test
    void malformedJsonReturnsInvalidArgument() {
        assertThatThrownBy(() -> host.putData(dataRequest("{")))
                .isInstanceOfSatisfying(StatusRuntimeException.class, exception -> {
                    assertThat(exception.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
                    assertThat(exception.getStatus().getDescription()).isEqualTo("Invalid JSON payload");
                });
        verifyNoInteractions(dataStore);
    }

    @Test
    void pluginIdentityMismatchRemainsPermissionDenied() {
        PluginDataRequest request = dataRequest("{}").toBuilder().setPluginId("other").build();

        assertThatThrownBy(() -> host.putData(request))
                .isInstanceOfSatisfying(StatusRuntimeException.class, exception -> {
                    assertThat(exception.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
                    assertThat(exception.getStatus().getDescription()).isEqualTo("Plugin identity mismatch");
                });
        verifyNoInteractions(dataStore);
    }

    private void writeJson(String target, String json) {
        switch (target) {
            case "data" -> host.putData(dataRequest(json));
            case "config" -> host.updateConfig(ConfigRequest.newBuilder()
                    .setPluginId("demo").setConfigJson(json).build());
            case "account" -> host.updateAccount(AccountRequest.newBuilder()
                    .setPluginId("demo").setAccountId("account-1").setAccountJson(json).build());
            default -> throw new IllegalArgumentException("Unknown target: " + target);
        }
    }

    private PluginDataRequest dataRequest(String json) {
        return PluginDataRequest.newBuilder().setPluginId("demo")
                .setCollection("runs").setKey("last").setDataJson(json).build();
    }
}
