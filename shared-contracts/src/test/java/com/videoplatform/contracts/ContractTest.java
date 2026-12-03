package com.videoplatform.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videoplatform.contracts.grpc.jobcontrol.JobControlServiceGrpc;
import com.videoplatform.contracts.grpc.storage.FileRef;
import com.videoplatform.contracts.grpc.storage.StorageServiceGrpc;
import com.videoplatform.contracts.jms.JobMessage;
import com.videoplatform.contracts.jms.JobParameters;
import com.videoplatform.contracts.jms.JobType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ContractTest {
    @Test
    void serializesJmsMessages() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JobMessage message = new JobMessage("job", "video", JobType.ANALYZE_VIDEO, new JobParameters(null, null));
        assertEquals("{\"jobId\":\"job\",\"videoId\":\"video\",\"type\":\"ANALYZE_VIDEO\",\"parameters\":{}}", mapper.writeValueAsString(message));
        assertEquals(message, mapper.readValue(mapper.writeValueAsString(message), JobMessage.class));
    }

    @Test
    void exposesGeneratedContracts() throws Exception {
        FileRef ref = FileRef.newBuilder().setVideoId("video").setFilename("original.mp4").build();
        assertEquals(ref, FileRef.parseFrom(ref.toByteArray()));
        assertEquals("videoplatform.storage.StorageService", StorageServiceGrpc.SERVICE_NAME);
        assertEquals("videoplatform.jobcontrol.JobControlService", JobControlServiceGrpc.SERVICE_NAME);
    }
}
