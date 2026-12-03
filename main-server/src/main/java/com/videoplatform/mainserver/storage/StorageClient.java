package com.videoplatform.mainserver.storage;

import com.google.protobuf.ByteString;
import com.videoplatform.contracts.grpc.storage.FileChunk;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileMetadata;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.grpc.storage.UploadChunk;
import com.videoplatform.contracts.grpc.storage.UploadResponse;
import com.videoplatform.mainserver.config.StorageConfig;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Iterator;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;

public final class StorageClient implements AutoCloseable {
    private final StorageConfig config;
    private final ManagedChannel channel;
    private final StorageServiceGrpc.StorageServiceStub asyncStub;
    private final StorageServiceGrpc.StorageServiceBlockingStub blockingStub;

    public StorageClient(StorageConfig config) {
        this(ManagedChannelBuilder.forAddress(config.host(), config.port()).usePlaintext()
                .maxInboundMessageSize(config.maxInboundMessageSize()).build(), config);
    }

    public StorageClient(ManagedChannel channel, StorageConfig config) {
        this.channel = Objects.requireNonNull(channel);
        this.config = Objects.requireNonNull(config);
        this.asyncStub = StorageServiceGrpc.newStub(channel);
        this.blockingStub = StorageServiceGrpc.newBlockingStub(channel);
    }

    public FileInfo upload(FileRef file, InputStream source, OptionalLong expectedSize) throws IOException {
        Objects.requireNonNull(file);
        Objects.requireNonNull(source);
        Objects.requireNonNull(expectedSize);
        if (expectedSize.isPresent() && expectedSize.getAsLong() <= 0) {
            throw new StorageException(Status.Code.INVALID_ARGUMENT, null);
        }
        if (expectedSize.isPresent() && expectedSize.getAsLong() > config.maxFileSizeBytes()) {
            throw new StorageException(Status.Code.RESOURCE_EXHAUSTED, null, false);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.transferTimeoutSeconds());
        UploadObserver observer = new UploadObserver();
        long count = 0;
        try {
            asyncStub.withDeadlineAfter(config.transferTimeoutSeconds(), TimeUnit.SECONDS).uploadFile(observer);
            FileMetadata.Builder metadata = FileMetadata.newBuilder().setFile(file);
            if (expectedSize.isPresent()) {
                metadata.setSizeBytes(expectedSize.getAsLong());
            }
            observer.send(UploadChunk.newBuilder().setMetadata(metadata).build(), deadline);
            byte[] buffer = new byte[config.chunkSizeBytes()];
            while (true) {
                observer.awaitReady(deadline);
                int length = source.read(buffer);
                if (length < 0) {
                    break;
                }
                if (length == 0) {
                    continue;
                }
                if (length > config.maxFileSizeBytes() - count) {
                    throw new StorageException(Status.Code.RESOURCE_EXHAUSTED, null, false);
                }
                count += length;
                if (expectedSize.isPresent() && count > expectedSize.getAsLong()) {
                    throw new StorageException(Status.Code.INVALID_ARGUMENT, null);
                }
                observer.send(UploadChunk.newBuilder().setData(ByteString.copyFrom(buffer, 0, length)).build(), deadline);
            }
            if (count == 0 || (expectedSize.isPresent() && count != expectedSize.getAsLong())) {
                throw new StorageException(Status.Code.INVALID_ARGUMENT, null);
            }
            observer.finish();
            UploadResponse response = observer.awaitResponse(deadline);
            if (!response.hasInfo() || !response.getInfo().hasFile()
                    || !file.equals(response.getInfo().getFile()) || response.getInfo().getSizeBytes() != count) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
            return response.getInfo();
        } catch (IOException | RuntimeException e) {
            observer.cancel(e);
            if (e instanceof StatusRuntimeException grpcError) {
                throw failure(grpcError);
            }
            throw e;
        }
    }

    public FileInfo getFileInfo(FileRef file) throws IOException {
        Objects.requireNonNull(file);
        try {
            FileInfo info = blockingStub.withDeadlineAfter(config.unaryTimeoutSeconds(), TimeUnit.SECONDS)
                    .getFileInfo(FileRequest.newBuilder().setFile(file).build());
            if (!info.hasFile() || !file.equals(info.getFile()) || info.getSizeBytes() <= 0
                    || info.getSizeBytes() > config.maxFileSizeBytes() || info.getContentType().isBlank()) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
            return info;
        } catch (StatusRuntimeException e) {
            throw failure(e);
        }
    }

    public void download(FileRef file, OutputStream destination, long expectedSize) throws IOException {
        Objects.requireNonNull(file);
        Objects.requireNonNull(destination);
        if (expectedSize < 0 || expectedSize > config.maxFileSizeBytes()) {
            throw new StorageException(Status.Code.INVALID_ARGUMENT, null);
        }
        Context.CancellableContext context = Context.current().withCancellation();
        Context previous = context.attach();
        try {
            Iterator<FileChunk> chunks = blockingStub.withDeadlineAfter(config.transferTimeoutSeconds(), TimeUnit.SECONDS)
                    .downloadFile(FileRequest.newBuilder().setFile(file).build());
            long count = 0;
            while (chunks.hasNext()) {
                ByteString data = chunks.next().getData();
                int length = data.size();
                if (length == 0 || length > 65536 || length > expectedSize - count) {
                    throw new StorageException(Status.Code.INTERNAL, null);
                }
                data.writeTo(destination);
                count += length;
            }
            if (count != expectedSize) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
        } catch (StatusRuntimeException e) {
            throw failure(e);
        } finally {
            context.detach(previous);
            context.cancel(null);
        }
    }

    public boolean delete(FileRef file) throws IOException {
        Objects.requireNonNull(file);
        try {
            return blockingStub.withDeadlineAfter(config.unaryTimeoutSeconds(), TimeUnit.SECONDS)
                    .deleteFile(FileRequest.newBuilder().setFile(file).build()).getDeleted();
        } catch (StatusRuntimeException e) {
            throw failure(e);
        }
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private StorageException failure(Throwable error) {
        return new StorageException(Status.fromThrowable(error).getCode(), error);
    }

    private final class UploadObserver implements ClientResponseObserver<UploadChunk, UploadResponse> {
        private ClientCallStreamObserver<UploadChunk> stream;
        private UploadResponse response;
        private Throwable failure;
        private boolean completed;

        @Override
        public synchronized void beforeStart(ClientCallStreamObserver<UploadChunk> stream) {
            this.stream = stream;
            stream.setOnReadyHandler(() -> {
                synchronized (UploadObserver.this) {
                    UploadObserver.this.notifyAll();
                }
            });
            notifyAll();
        }

        @Override
        public synchronized void onNext(UploadResponse response) {
            if (this.response != null) {
                failure = Status.INTERNAL.withDescription("Multiple upload responses").asRuntimeException();
            } else {
                this.response = response;
            }
            notifyAll();
        }

        @Override
        public synchronized void onError(Throwable error) {
            failure = error;
            completed = true;
            notifyAll();
        }

        @Override
        public synchronized void onCompleted() {
            completed = true;
            notifyAll();
        }

        synchronized void awaitReady(long deadline) throws IOException {
            while (stream == null || !stream.isReady()) {
                checkFailure();
                if (completed) {
                    throw new StorageException(Status.Code.INTERNAL, null);
                }
                await(deadline);
            }
            checkFailure();
            if (completed) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
        }

        synchronized void send(UploadChunk chunk, long deadline) throws IOException {
            awaitReady(deadline);
            stream.onNext(chunk);
        }

        synchronized void finish() throws IOException {
            checkFailure();
            if (completed) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
            stream.onCompleted();
        }

        synchronized UploadResponse awaitResponse(long deadline) throws IOException {
            while (!completed) {
                checkFailure();
                await(deadline);
            }
            checkFailure();
            if (response == null) {
                throw new StorageException(Status.Code.INTERNAL, null);
            }
            return response;
        }

        synchronized void cancel(Throwable cause) {
            if (stream != null && !completed) {
                stream.cancel("Upload interrupted", cause);
            }
            notifyAll();
        }

        private void checkFailure() throws StorageException {
            if (failure != null) {
                throw failure(failure);
            }
        }

        private void await(long deadline) throws IOException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new StorageException(Status.Code.DEADLINE_EXCEEDED, null);
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Storage operation interrupted");
                interrupted.initCause(e);
                throw interrupted;
            }
        }
    }
}
