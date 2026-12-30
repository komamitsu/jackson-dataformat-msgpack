//
// MessagePack for Java
//
//    Licensed under the Apache License, Version 2.0 (the "License");
//    you may not use this file except in compliance with the License.
//    You may obtain a copy of the License at
//
//        http://www.apache.org/licenses/LICENSE-2.0
//
//    Unless required by applicable law or agreed to in writing, software
//    distributed under the License is distributed on an "AS IS" BASIS,
//    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
//    See the License for the specific language governing permissions and
//    limitations under the License.
//
package org.komamitsu.jackson.dataformat.msgpack;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TimestampExtensionModuleTest
{
    private ObjectMapper objectMapper;
    private final SingleInstant singleInstant = new SingleInstant();
    private final TripleInstants tripleInstants = new TripleInstants();

    private static class SingleInstant
    {
        public Instant instant;
    }

    private static class TripleInstants
    {
        public Instant a;
        public Instant b;
        public Instant c;
    }

    @BeforeEach
    public void setUp()
            throws Exception
    {
        objectMapper = MessagePackMapper.builder(new MessagePackFactory())
                .addModule(TimestampExtensionModule.INSTANCE)
                .build();
    }

    @Test
    public void testSingleInstantPojo()
            throws IOException
    {
        singleInstant.instant = Instant.now();
        byte[] bytes = objectMapper.writeValueAsBytes(singleInstant);
        SingleInstant deserialized = objectMapper.readValue(bytes, SingleInstant.class);
        assertEquals(singleInstant.instant, deserialized.instant);
    }

    @Test
    public void testTripleInstantsPojo()
            throws IOException
    {
        Instant now = Instant.now();
        tripleInstants.a = now.minusSeconds(1);
        tripleInstants.b = now;
        tripleInstants.c = now.plusSeconds(1);
        byte[] bytes = objectMapper.writeValueAsBytes(tripleInstants);
        TripleInstants deserialized = objectMapper.readValue(bytes, TripleInstants.class);
        assertEquals(now.minusSeconds(1), deserialized.a);
        assertEquals(now, deserialized.b);
        assertEquals(now.plusSeconds(1), deserialized.c);
    }

    @Test
    public void serialize32BitFormat()
            throws IOException
    {
        singleInstant.instant = Instant.ofEpochSecond(Instant.now().getEpochSecond());

        byte[] bytes = objectMapper.writeValueAsBytes(singleInstant);

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            assertEquals("instant", unpacker.unpackString());
            assertEquals(4, unpacker.unpackExtensionTypeHeader().getLength());
        }

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(singleInstant.instant, unpacker.unpackTimestamp());
        }
    }

    @Test
    public void serialize64BitFormat()
            throws IOException
    {
        singleInstant.instant = Instant.ofEpochSecond(Instant.now().getEpochSecond(), 1234);

        byte[] bytes = objectMapper.writeValueAsBytes(singleInstant);

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            assertEquals("instant", unpacker.unpackString());
            assertEquals(8, unpacker.unpackExtensionTypeHeader().getLength());
        }

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(singleInstant.instant, unpacker.unpackTimestamp());
        }
    }

    @Test
    public void serialize96BitFormat()
            throws IOException
    {
        singleInstant.instant = Instant.ofEpochSecond(19880866800L /* 2600-01-01 */, 1234);

        byte[] bytes = objectMapper.writeValueAsBytes(singleInstant);

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            assertEquals("instant", unpacker.unpackString());
            assertEquals(12, unpacker.unpackExtensionTypeHeader().getLength());
        }

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(singleInstant.instant, unpacker.unpackTimestamp());
        }
    }

    @Test
    public void deserialize32BitFormat()
            throws IOException
    {
        Instant instant = Instant.ofEpochSecond(Instant.now().getEpochSecond());

        ByteArrayOutputStream os = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(os)) {
            packer.packMapHeader(1)
                    .packString("instant")
                    .packTimestamp(instant);
        }

        byte[] bytes = os.toByteArray();
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(4, unpacker.unpackExtensionTypeHeader().getLength());
        }

        SingleInstant deserialized = objectMapper.readValue(bytes, SingleInstant.class);
        assertEquals(instant, deserialized.instant);
    }

    @Test
    public void deserialize64BitFormat()
            throws IOException
    {
        Instant instant = Instant.ofEpochSecond(Instant.now().getEpochSecond(), 1234);

        ByteArrayOutputStream os = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(os)) {
            packer.packMapHeader(1)
                    .packString("instant")
                    .packTimestamp(instant);
        }

        byte[] bytes = os.toByteArray();
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(8, unpacker.unpackExtensionTypeHeader().getLength());
        }

        SingleInstant deserialized = objectMapper.readValue(bytes, SingleInstant.class);
        assertEquals(instant, deserialized.instant);
    }

    @Test
    public void deserialize96BitFormat()
            throws IOException
    {
        Instant instant = Instant.ofEpochSecond(19880866800L /* 2600-01-01 */, 1234);

        ByteArrayOutputStream os = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(os)) {
            packer.packMapHeader(1)
                    .packString("instant")
                    .packTimestamp(instant);
        }

        byte[] bytes = os.toByteArray();
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            unpacker.unpackMapHeader();
            unpacker.unpackString();
            assertEquals(12, unpacker.unpackExtensionTypeHeader().getLength());
        }

        SingleInstant deserialized = objectMapper.readValue(bytes, SingleInstant.class);
        assertEquals(instant, deserialized.instant);
    }

    private static byte[] timestamp96(long epochSecond)
    {
        // ext8, 12 bytes, type -1, then 32-bit nanoseconds and 64-bit seconds.
        return ByteBuffer.allocate(15)
                .put((byte) 0xc7).put((byte) 12).put((byte) -1)
                .putInt(0).putLong(epochSecond)
                .array();
    }

    // The wire format has room for far more seconds than an Instant can hold. Such a value is
    // bad input, so it must be reported as a JacksonException also when it is the root value.
    @Test
    public void aTimestampBeyondTheRangeOfInstantIsReportedAsBadInput()
    {
        long max = Instant.MAX.getEpochSecond();
        long min = Instant.MIN.getEpochSecond();
        assertEquals(Instant.ofEpochSecond(max), objectMapper.readValue(timestamp96(max), Instant.class));
        assertEquals(Instant.ofEpochSecond(min), objectMapper.readValue(timestamp96(min), Instant.class));
        for (long seconds : new long[] {max + 1, min - 1, Long.MAX_VALUE, Long.MIN_VALUE}) {
            JacksonException e = assertThrows(JacksonException.class,
                    () -> objectMapper.readValue(timestamp96(seconds), Instant.class));
            assertTrue(e.getMessage().contains("Timestamp seconds out of range: " + seconds), e.getMessage());
        }
    }
}
