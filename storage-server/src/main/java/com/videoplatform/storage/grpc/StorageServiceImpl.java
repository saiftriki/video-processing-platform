package com.videoplatform.storage.grpc;

import com.google.protobuf.ByteString;
import com.videoplatform.contracts.grpc.storage.DeleteResponse;
import com.videoplatform.contracts.grpc.storage.FileChunk;
import com.videoplatform.contracts.grpc.storage.FileInfo;
import com.videoplatform.contracts.grpc.storage.FileRequest;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.grpc.storage.UploadChunk;
import com.videoplatform.contracts.grpc.storage.UploadResponse;
import com.videoplatform.storage.files.FileStorage;
import com.videoplatform.storage.files.UploadSession;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class StorageServiceImpl extends StorageServiceGrpc.StorageServiceImplBase {
    private static final Logger LOGGER = Logger.getLogger(StorageServiceImpl.class.getName());
    private final FileStorage storage;
    private final Semaphore permits;
    private final Executor executor;
    private final int chunkSize;

    public StorageServiceImpl(FileStorage storage, int maxTransfers, int chunkSize, Executor executor) {
        this.storage = storage;
        this.permits = new Semaphore(maxTransfers);
        this.chunkSize = chunkSize;
        this.executor = executor;
    }

    private Throwable error(Throwable error) {
        if (error instanceof StatusRuntimeException) return error;
        LOGGER.log(Level.WARNING, "Storage operation failed", error);
        return Status.INTERNAL.withDescription("Storage operation failed").asRuntimeException();
    }

    @Override public StreamObserver<UploadChunk> uploadFile(StreamObserver<UploadResponse> response) {
        ServerCallStreamObserver<UploadResponse> call = (ServerCallStreamObserver<UploadResponse>) response;
        if (!permits.tryAcquire()) {
            response.onError(Status.RESOURCE_EXHAUSTED.withDescription("Transfer limit reached").asRuntimeException());
            return new StreamObserver<>() { public void onNext(UploadChunk value) {} public void onError(Throwable t) {} public void onCompleted() {} };
        }
        call.disableAutoRequest();
        class Upload implements StreamObserver<UploadChunk> {
            private UploadSession session;
            private boolean terminal;
            private synchronized void cleanup() {
                if (terminal) return;
                terminal = true;
                try { storage.abortUpload(session); } catch (IOException e) { LOGGER.log(Level.WARNING, "Upload cleanup failed", e); }
                permits.release();
            }
            @Override public synchronized void onNext(UploadChunk value) {
                if (terminal) return;
                try {
                    if (session == null) {
                        if (!value.hasMetadata() || !value.getMetadata().hasFile()) throw Status.INVALID_ARGUMENT.withDescription("Metadata required").asRuntimeException();
                        var metadata = value.getMetadata();
                        session = storage.beginUpload(metadata.getFile(), metadata.hasSizeBytes() ? metadata.getSizeBytes() : null);
                    } else {
                        if (!value.hasData()) throw Status.INVALID_ARGUMENT.withDescription("Data required").asRuntimeException();
                        storage.writeChunk(session, value.getData().toByteArray());
                    }
                    call.request(1);
                } catch (Throwable e) { cleanup(); if (!call.isCancelled()) response.onError(error(e)); }
            }
            @Override public void onError(Throwable t) { cleanup(); }
            @Override public synchronized void onCompleted() {
                if (terminal) return;
                try {
                    if (session == null) throw Status.INVALID_ARGUMENT.withDescription("Metadata required").asRuntimeException();
                    FileInfo info = storage.completeUpload(session);
                    cleanup();
                    response.onNext(UploadResponse.newBuilder().setInfo(info).build());
                    response.onCompleted();
                } catch (Throwable e) { cleanup(); if (!call.isCancelled()) response.onError(error(e)); }
            }
        }
        Upload upload = new Upload();
        call.setOnCancelHandler(upload::cleanup);
        call.request(1);
        return upload;
    }

    @Override public void downloadFile(FileRequest request, StreamObserver<FileChunk> response) {
        ServerCallStreamObserver<FileChunk> call = (ServerCallStreamObserver<FileChunk>) response;
        if (!permits.tryAcquire()) { response.onError(Status.RESOURCE_EXHAUSTED.withDescription("Transfer limit reached").asRuntimeException()); return; }
        try {
            if (!request.hasFile()) throw Status.INVALID_ARGUMENT.withDescription("File required").asRuntimeException();
            InputStream input = storage.openDownload(request.getFile());
            class Download implements Runnable {
                private final AtomicBoolean scheduled = new AtomicBoolean();
                private final AtomicBoolean closed = new AtomicBoolean();
                private void close() {
                    if (closed.compareAndSet(false, true)) {
                        try { input.close(); } catch (IOException e) { LOGGER.log(Level.WARNING, "Download cleanup failed", e); }
                        permits.release();
                    }
                }
                private void schedule() {
                    if (closed.get() || !scheduled.compareAndSet(false, true)) return;
                    try { executor.execute(this); } catch (RejectedExecutionException e) {
                        scheduled.set(false); close(); if (!call.isCancelled()) response.onError(Status.RESOURCE_EXHAUSTED.asRuntimeException());
                    }
                }
                @Override public void run() {
                    try {
                        byte[] buffer = new byte[chunkSize];
                        while (!closed.get() && call.isReady() && !call.isCancelled()) {
                            int count = input.read(buffer);
                            if (count < 0) { close(); response.onCompleted(); return; }
                            response.onNext(FileChunk.newBuilder().setData(ByteString.copyFrom(buffer, 0, count)).build());
                        }
                    } catch (Throwable e) { close(); if (!call.isCancelled()) response.onError(error(e)); }
                    finally { scheduled.set(false); if (!closed.get() && call.isReady()) schedule(); }
                }
            }
            Download download = new Download();
            call.setOnCancelHandler(download::close);
            call.setOnReadyHandler(download::schedule);
            if (call.isReady()) download.schedule();
        } catch (Throwable e) { permits.release(); response.onError(error(e)); }
    }

    @Override public void getFileInfo(FileRequest request, StreamObserver<FileInfo> response) {
        try {
            if (!request.hasFile()) throw Status.INVALID_ARGUMENT.withDescription("File required").asRuntimeException();
            response.onNext(storage.getFileInfo(request.getFile())); response.onCompleted();
        } catch (Throwable e) { response.onError(error(e)); }
    }

    @Override public void deleteFile(FileRequest request, StreamObserver<DeleteResponse> response) {
        try {
            if (!request.hasFile()) throw Status.INVALID_ARGUMENT.withDescription("File required").asRuntimeException();
            response.onNext(DeleteResponse.newBuilder().setDeleted(storage.deleteFile(request.getFile())).build()); response.onCompleted();
        } catch (Throwable e) { response.onError(error(e)); }
    }
}
