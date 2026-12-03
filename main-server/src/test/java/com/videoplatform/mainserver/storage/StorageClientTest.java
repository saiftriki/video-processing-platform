package com.videoplatform.mainserver.storage;

import com.google.protobuf.ByteString;
import com.videoplatform.contracts.grpc.storage.DeleteResponse;
import com.videoplatform.contracts.grpc.storage.FileChunk;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.grpc.storage.UploadChunk;
import com.videoplatform.contracts.grpc.storage.UploadResponse;
import com.videoplatform.mainserver.config.StorageConfig;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.OptionalLong;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StorageClientTest {
    @Test
    void streamsWithoutClosingCallerStreamsAndPreservesBytes() throws Exception {
        TestStorage service = new TestStorage();
        Server server = NettyServerBuilder.forPort(0).addService(service).build().start();
        try (StorageClient client = new StorageClient(new StorageConfig("localhost", server.getPort(), 2_000_000, 65536, 1048576, 5, 15))) {
            FileRef ref = file();
            byte[] data = new byte[1_200_000];
            new Random(42).nextBytes(data);
            class Input extends ByteArrayInputStream {
                boolean closed;
                Input(byte[] bytes) { super(bytes); }
                @Override public void close() { closed = true; }
            }
            class Output extends ByteArrayOutputStream {
                boolean closed;
                @Override public void close() { closed = true; }
            }
            Input input = new Input(data);
            FileInfo info = client.upload(ref, input, OptionalLong.empty());
            assertEquals(data.length, info.getSizeBytes());
            assertFalse(input.closed);
            assertEquals(info, client.getFileInfo(ref));
            Output output = new Output();
            client.download(ref, output, data.length);
            assertArrayEquals(data, output.toByteArray());
            assertFalse(output.closed);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var first = executor.submit(() -> {
                    ByteArrayOutputStream copy = new ByteArrayOutputStream();
                    client.download(ref, copy, data.length);
                    return copy.toByteArray();
                });
                var second = executor.submit(() -> {
                    ByteArrayOutputStream copy = new ByteArrayOutputStream();
                    client.download(ref, copy, data.length);
                    return copy.toByteArray();
                });
                assertArrayEquals(data, first.get(20, TimeUnit.SECONDS));
                assertArrayEquals(data, second.get(20, TimeUnit.SECONDS));
            }
            assertEquals(true, client.delete(ref));
            assertEquals(false, client.delete(ref));
            assertEquals(Status.Code.NOT_FOUND, assertThrows(StorageException.class, () -> client.getFileInfo(ref)).code());
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void respectsUnaryDeadline() throws Exception {
        TestStorage service = new TestStorage();
        Server server = NettyServerBuilder.forPort(0).addService(service).build().start();
        try (StorageClient client = new StorageClient(new StorageConfig("localhost", server.getPort(), 100, 32, 1048576, 1, 10))) {
            FileRef ref = file().toBuilder().setFilename("thumbnail.jpg").build();
            StorageException error = assertThrows(StorageException.class, () -> client.getFileInfo(ref));
            assertEquals(Status.Code.DEADLINE_EXCEEDED, error.code());
            assertEquals(true, error.isTemporary());
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsInvalidSizesAndPropagatesOutputFailure() throws Exception {
        TestStorage service = new TestStorage();
        Server server = NettyServerBuilder.forPort(0).addService(service).build().start();
        try (StorageClient client = new StorageClient(new StorageConfig("localhost", server.getPort(), 100, 32, 1048576, 5, 10))) {
            FileRef ref = file();
            assertThrows(IOException.class, () -> client.upload(ref, new ByteArrayInputStream(new byte[101]), OptionalLong.empty()));
            assertThrows(IOException.class, () -> client.upload(ref, new ByteArrayInputStream(new byte[5]), OptionalLong.of(6)));
            client.upload(ref, new ByteArrayInputStream(new byte[10]), OptionalLong.of(10));
            assertThrows(IOException.class, () -> client.download(ref, new ByteArrayOutputStream(), 11));
            assertThrows(IOException.class, () -> client.download(ref, new OutputStream() {
                @Override public void write(int value) throws IOException { throw new IOException("Disconnected"); }
            }, 10));
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static FileRef file() {
        return FileRef.newBuilder().setVideoId(UUID.randomUUID().toString()).setFilename("original.mp4").build();
    }

    private static final class TestStorage extends StorageServiceGrpc.StorageServiceImplBase {
        private volatile byte[] stored;
        private volatile FileRef reference;

        @Override public StreamObserver<UploadChunk> uploadFile(StreamObserver<UploadResponse> response) {
            return new StreamObserver<>() {
                private FileRef file;
                private final ByteArrayOutputStream output = new ByteArrayOutputStream();
                @Override public void onNext(UploadChunk chunk) {
                    if (chunk.hasMetadata()) file = chunk.getMetadata().getFile();
                    else if (chunk.hasData()) output.writeBytes(chunk.getData().toByteArray());
                }
                @Override public void onError(Throwable error) { }
                @Override public void onCompleted() {
                    reference = file;
                    stored = output.toByteArray();
                    response.onNext(UploadResponse.newBuilder().setInfo(info()).build());
                    response.onCompleted();
                }
            };
        }

        @Override public void getFileInfo(FileRequest request, StreamObserver<FileInfo> response) {
            if (request.getFile().getFilename().equals("thumbnail.jpg")) return;
            if (stored == null || !request.getFile().equals(reference)) {
                response.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            response.onNext(info());
            response.onCompleted();
        }

        @Override public void downloadFile(FileRequest request, StreamObserver<FileChunk> response) {
            byte[] bytes = stored;
            if (bytes == null || !request.getFile().equals(reference)) {
                response.onError(Status.NOT_FOUND.asRuntimeException());
                return;
            }
            for (int offset = 0; offset < bytes.length; offset += 4096) {
                response.onNext(FileChunk.newBuilder().setData(ByteString.copyFrom(bytes, offset, Math.min(4096, bytes.length - offset))).build());
            }
            response.onCompleted();
        }

        @Override public void deleteFile(FileRequest request, StreamObserver<DeleteResponse> response) {
            boolean deleted = stored != null && request.getFile().equals(reference);
            if (deleted) stored = null;
            response.onNext(DeleteResponse.newBuilder().setDeleted(deleted).build());
            response.onCompleted();
        }

        private FileInfo info() {
            return FileInfo.newBuilder().setFile(reference).setSizeBytes(stored.length).setContentType("video/mp4").build();
        }
    }
}
