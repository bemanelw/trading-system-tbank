package com.chernyugov.trading.service.tbank;

import io.grpc.Metadata;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.stub.MetadataUtils;

import java.io.IOException;

public final class TinkoffGrpcChannelFactory {
    private static final String MARKET_HOST = "invest-public-api.tbank.ru";
    private static final String SANDBOX_HOST = "sandbox-invest-public-api.tbank.ru";
    private static final String CA_RESOURCE = "/tinvest/russian-trusted-root-ca.pem";

    private TinkoffGrpcChannelFactory() {}

    public static NettyChannelBuilder create(boolean sandbox, String token, String application) {
        var headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
        headers.put(Metadata.Key.of("x-app-name", Metadata.ASCII_STRING_MARSHALLER), application);
        return NettyChannelBuilder.forAddress(sandbox ? SANDBOX_HOST : MARKET_HOST, 443)
                .sslContext(tlsContext())
                .intercept(MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private static SslContext tlsContext() {
        try (var root = TinkoffGrpcChannelFactory.class.getResourceAsStream(CA_RESOURCE)) {
            if (root == null) {
                throw new IllegalStateException("Корневой сертификат Т‑Инвестиций отсутствует в ресурсах");
            }
            return GrpcSslContexts.forClient().trustManager(root).build();
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось настроить TLS для Т‑Инвестиций", e);
        }
    }
}
