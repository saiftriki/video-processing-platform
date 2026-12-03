package com.videoplatform.storage;

import com.google.protobuf.ByteString;
import com.videoplatform.contracts.grpc.storage.FileChunk;
import com.videoplatform.contracts.grpc.storage.FileMetadata;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.grpc.storage.UploadChunk;
import com.videoplatform.contracts.grpc.storage.UploadResponse;
import com.videoplatform.storage.files.FileStorage;
import com.videoplatform.storage.grpc.StorageServiceImpl;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageGrpcTest {
    @TempDir Path directory;

    @Test void streamsFilesOverGrpc() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        Server server = NettyServerBuilder.forPort(0).addService(new StorageServiceImpl(new FileStorage(directory, 2000000, 65536), 8, 65536, executor)).build().start();
        ManagedChannel channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        try {
            byte[] data = new byte[1200000];
            new Random(42).nextBytes(data);
            FileRef file = FileRef.newBuilder().setVideoId(UUID.randomUUID().toString()).setFilename("original.mov").build();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<UploadResponse> result = new AtomicReference<>();
            StreamObserver<UploadChunk> upload = StorageServiceGrpc.newStub(channel).uploadFile(new StreamObserver<>() {
                public void onNext(UploadResponse value) { result.set(value); }
                public void onError(Throwable value) { error.set(value); done.countDown(); }
                public void onCompleted() { done.countDown(); }
            });
            upload.onNext(UploadChunk.newBuilder().setMetadata(FileMetadata.newBuilder().setFile(file).setSizeBytes(data.length)).build());
            for (int offset = 0; offset < data.length; offset += 65536) {
                upload.onNext(UploadChunk.newBuilder().setData(ByteString.copyFrom(data, offset, Math.min(65536, data.length - offset))).build());
            }
            upload.onCompleted();
            assertTrue(done.await(20, TimeUnit.SECONDS));
            assertNull(error.get());
            assertEquals(data.length, result.get().getInfo().getSizeBytes());
            var chunks = StorageServiceGrpc.newBlockingStub(channel).withDeadlineAfter(20, TimeUnit.SECONDS).downloadFile(FileRequest.newBuilder().setFile(file).build());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            while (chunks.hasNext()) { FileChunk chunk = chunks.next(); chunk.getData().writeTo(output); }
            assertArrayEquals(data, output.toByteArray());
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }
}
