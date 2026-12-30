# Internal design

How the library encodes and decodes MessagePack on top of Jackson 3's streaming API. This is
for people changing the code; the README covers usage.

## 1. Class map

```mermaid
flowchart LR
    subgraph Jackson
        OM[ObjectMapper / databind]
        TSF[TokenStreamFactory]
        IOC[IOContext + BufferRecycler]
        SYM[ByteQuadsCanonicalizer]
    end
    subgraph This library
        F[MessagePackFactory]
        G[MessagePackGenerator]
        W[MessagePackWriter]
        P[MessagePackParser]
        R[MessagePackReader]
        WC[MessagePackWriteContext]
        RC[MessagePackReadContext]
        MF[MessageFormat / Code]
    end
    OM --> F
    TSF --- F
    F -->|createGenerator| G
    F -->|createParser| P
    G --> W
    G --> WC
    P --> R
    P --> RC
    W --> MF
    R --> MF
    IOC -.borrows buffers.-> W
    IOC -.borrows buffers.-> R
    SYM -.property names.-> R
```

| Class | Role |
|---|---|
| `MessagePackFactory` / `MessagePackFactoryBuilder` | Jackson `TokenStreamFactory`. Owns the root symbol table and the format options (str8, integer keys, custom extension deserializers). |
| `MessagePackGenerator` | Jackson `JsonGenerator`. Maps write calls to writer calls and tracks the write context. |
| `MessagePackWriter` | Encodes values into a byte buffer and writes it to the `OutputStream`. Knows nothing about Jackson tokens. |
| `MessagePackWriteContext` | Jackson `TokenStreamContext` for writing: element counts, property-name state, header position of each open container. |
| `MessagePackParser` | Jackson `JsonParser`. Turns decoded values into tokens and holds the current value. |
| `MessagePackReader` | Decodes values from a byte array or an `InputStream` through a buffer. |
| `MessagePackReadContext` | Jackson `TokenStreamContext` for reading: expected element counts, current name. |
| `MessageFormat` / `Code` | The format-byte table of the MessagePack spec. |
| `MessagePackMapper` | Jackson `ObjectMapper` for this format. Writes `Short` and `Byte` map keys through `writePropertyId`, as Jackson does for `Integer` and `Long`, writes a `UUID` value as its string rather than 16 bytes of binary so it reads back, and registers `UnreadableKeyGuard` (2.6). |
| `TimestampExtensionModule`, `MessagePackExtensionType`, `ExtensionTypeCustomDeserializers` | Extension type (-1 timestamp, and user-defined types). |

msgpack-core is not used at runtime. It is a test dependency, used as the reference
implementation that every encoded and decoded value is compared against.

## 2. Write path

### 2.1 The problem: counted containers

A MessagePack array or map header carries the element count and precedes the elements.
Jackson's streaming API delivers elements one by one and only signals the end with
`writeEndArray`/`writeEndObject`. So the header cannot be final until the container closes,
and the bytes between the header and the close must still be in memory to patch it.

CBOR and Smile do not have this problem (CBOR has indefinite-length containers with a break
marker, Smile has start/end markers), which is why Jackson's own binary generators stream
every byte straight out and this one cannot.

### 2.2 Hold mode and header patching

`MessagePackWriter` keeps one output buffer. While no container is open, the buffer is
flushed to the stream whenever it fills. While a container is open (`holdDepth > 0`), the
buffer is never flushed; it grows instead, so the header stays reachable.

```mermaid
sequenceDiagram
    participant Gen as MessagePackGenerator
    participant Ctx as MessagePackWriteContext
    participant W as MessagePackWriter
    Gen->>W: openContainer(map, sizeHint)
    Note over W: holdDepth++<br/>reserve header bytes at offset h
    W-->>Gen: h
    Gen->>Ctx: setHeader(h, reservedLength)
    loop each element
        Gen->>W: packX(value)
        Note over W: buffer grows if full, never flushes
        Gen->>Ctx: writeValue() (count++)
    end
    Gen->>W: closeContainer(map, h, reservedLength, count)
    Note over W: finalHeaderLength = headerLength(count)<br/>if finalHeaderLength != reservedLength: shift elements by the difference<br/>write final header at h<br/>holdDepth--
    Gen->>Ctx: pop to parent
    Note over W: holdDepth == 0 again: next ensure() may flush
```

With no size hint, one byte is reserved (fixarray/fixmap, up to 15 elements). If the final
count needs a 3- or 5-byte header, the elements are shifted right once at close. With a size
hint (`writeStartArray(Object, int)`), the header for that size is written immediately and
close only patches it if the hint was wrong. Hints come from databind for collections of
known size and are used but not trusted: databind passes -1 when views or filters are
involved, and callers can be wrong.

### 2.2.1 Where the header is

`openContainer` returns the buffer offset at which it reserved the header, and the generator
stores it in the container's `MessagePackWriteContext` together with the number of bytes
reserved (`setHeader(offset, reservedLength)`). The count itself is not stored anywhere in
the buffer until close; the context counts elements as they are written
(`getEntryCount()`), and `closeContainer` gets all three from the context.

The offset is an index into the writer's buffer, and it stays valid for the whole time the
container is open because:

- the buffer is never flushed while `holdDepth > 0`, so bytes never move to the stream and
  offsets are never reset to 0;
- `grow()` copies the buffer from index 0 into the larger array, so every offset is the same
  in the new buffer;
- closing an inner container only shifts bytes *after* its own header, and every enclosing
  container's header lies before it, so outer offsets are unaffected.

Nested containers therefore just nest: each level's context holds its own offset, and
`holdDepth` counts open levels. Everything from the outermost open container's header
onward is in the buffer until that container closes; then `holdDepth` drops to 0 and the
next `ensure()` may flush.

### 2.2.2 When a flush is allowed

`flush()` is public API and databind calls it between values, so it can arrive while a
container is open:

```java
gen.writeStartObject();
gen.writeName("a");
gen.writeNumber(1);
gen.flush();            // here
```

At that moment the buffer holds:

```
offset   0    1    2    3
       +----+----+----+----+
       | ?? | a1 | 61 | 01 |
       +----+----+----+----+
         ^     \------------/
         |       "a": 1
         reserved for the map header; the entry count is still unknown
```

Writing those four bytes to the stream would send an unpatched header byte, and the mistake
could not be repaired afterwards because the bytes are already gone.

So `flush()` writes only at root, and the writer asserts the decision was right:

```mermaid
flowchart TD
    F["flush()"] --> R{"writeContext.inRoot()?"}
    R -- "no: containers open" --> S2["return: headers still to patch"]
    R -- yes --> W["writer.flush()"]
    W --> H{"holdDepth > 0?"}
    H -- yes --> E["IllegalStateException"]
    H -- no --> D["flushBuffer(), out.flush()"]
```

`holdDepth` is the writer's own count of open containers, kept in step with the generator's
context stack. Reaching the `IllegalStateException` branch means those two disagreed, which
is a bug in this library rather than caller error; the exception exists so the disagreement
is loud instead of producing a corrupt value.

### 2.3 Buffer ownership

Transitions are labelled "event, guard / action".

```mermaid
stateDiagram-v2
    [*] --> Borrowed: writer created / allocWriteEncodingBuffer()
    Borrowed --> Borrowed: buffer full, holdDepth == 0 / flushBuffer()
    Borrowed --> Owned: buffer full, holdDepth > 0 / grow(), releaseWriteEncodingBuffer(old)
    Owned --> Owned: buffer full / grow()
    Borrowed --> [*]: release() / releaseWriteEncodingBuffer(buf)
    Owned --> [*]: release() / drop buf
```

`grow()` allocates an array of twice the size (or as large as needed), copies the used part,
and makes it the current buffer.

The initial buffer comes from Jackson's `BufferRecycler` (8000 bytes by default) so that a
generator per `writeValueAsBytes` does not allocate. `grow()` is only reached inside an open
container, when flushing is not allowed. The borrowed buffer is handed back the moment it is
replaced, and a buffer the writer allocated itself is never given to the pool (the pool
would then hand oversized arrays to other users). Small values never reach `grow()`.

Retained memory per idle thread is dominated by Jackson's own `ByteArrayBuilder` pooling,
not by this writer; see `jmh/results/2026-09-19-stage-b-own-wire-format.md`.

### 2.4 Strings

`packString` needs the UTF-8 byte length before it can write the header, because the header
comes first and its size depends on that length (fixstr for up to 31 bytes, str8 up to 255,
str16 up to 65535, str32 above). Two private helpers do the work, both walking the chars of
the `String` directly with `charAt` and allocating nothing:

- `utf8Length(s)` returns how many bytes `s` takes in UTF-8. It writes nothing.
- `encodeUtf8(s, buf, off)` writes the UTF-8 bytes of `s` into `buf` starting at `off` and
  returns the index after the last byte written.

Counting the bytes first would mean walking every char twice. Instead, the char count is
used as a lower bound: a char is at least one byte, so a string of `n` chars needs at least
the header that `n` bytes would need. That many bytes are left free, the string is encoded
after them, and only if non-ASCII text pushed the byte length over the next header boundary
is the payload moved to make room.

```mermaid
flowchart TD
    S[packString s] --> W{3 * s.length + 5<br/>fits in the buffer?}
    W -->|yes| E0[ensure that much room:<br/>flush first if no container is open,<br/>grow if one is]
    E0 --> R[reserved = header size for s.length chars<br/>1, 2, 3 or 5 bytes]
    R --> E[write the UTF-8 bytes at pos + reserved<br/>encodeUtf8]
    E --> N{header size for the<br/>actual byte length == reserved?}
    N -->|yes, always for ASCII| H1[write the header into the reserved bytes]
    N -->|no| MV[arraycopy the bytes right<br/>by the difference]
    MV --> H2[write the larger header in front]
    W -->|no| C[count the UTF-8 bytes<br/>utf8Length]
    C --> HH[write the header for that length<br/>packRawStringHeader]
    HH --> R2{a container is open?}
    R2 -->|yes| G[grow the buffer,<br/>write the bytes<br/>encodeUtf8]
    R2 -->|no| SB[String.getBytes, then writePayload]
```

**In-place path.** With `"abc"` as the example (`pos` is where the value starts in the buffer):
3 chars need at least a fixstr header, so 1 byte is reserved.

```text
step 1: encodeUtf8(s, buf, pos + 1)         buf[pos] is skipped, not yet written

        index:   pos    pos+1  pos+2  pos+3
                +------+------+------+------+
                |  ??  |  a   |  b   |  c   |     end = pos + 4, byteLen = 3
                +------+------+------+------+

step 2a: 3 bytes still need a fixstr header, so it goes into the reserved byte (0xa0 | 3)

                +------+------+------+------+
                | 0xa3 |  a   |  b   |  c   |     pos = end
                +------+------+------+------+
```

For 20 CJK chars the reservation is again 1 byte (20 chars could be a fixstr) but the
result is 60 bytes, which needs str8. The bytes are moved right by one with an overlapping
in-place `System.arraycopy(buf, start, buf, start + 1, byteLen)` and the header is written
in front:

```text
step 2b: arraycopy the 60 bytes from pos+1 to pos+2, then write the 2-byte header

        index:   pos    pos+1  pos+2       pos+61
                +------+------+------+-----+------+
                | 0xd9 |  60  |  b0  | ... |  b59 |     pos = end + 1
                +------+------+------+-----+------+
```

The same happens at the str8/str16 boundary (over 255 bytes from at most 255 chars) and, in
principle, at str16/str32, though a string that long only fits a buffer already grown by an
open container. ASCII text never moves, because its byte length equals its char count.

**Two-pass path.** A string whose worst case (3 bytes per char plus the largest header) does
not fit in the buffer, about 2,660 chars with the default 8000-byte buffer, is counted first
with `utf8Length` and written after the header: into the grown buffer if a container is
open, else through `String.getBytes` and `writePayload`, which streams in buffer-sized
pieces.

Neither path allocates per character: `charAt` returns a primitive `char`, and the
`WriteStringBenchmark` gc profile shows 280 bytes per operation for 500 strings, which is the
generator itself. Measured against always counting first, the in-place path is ahead in
every case, including when the copy runs: 20 CJK chars (str8 shift) 51k against 41k ops/s,
50 ASCII chars 96k against 68k, 44 mixed chars 60k against 37k.

`utf8Length` and `encodeUtf8` must agree with each other and with `String.getBytes(UTF_8)`,
or the header would not match the bytes: an unpaired surrogate counts as one byte and is
written as `?`.

### 2.5 Close semantics

`close()` with containers still open follows Jackson's `AUTO_CLOSE_CONTENT` (on by default):

- On: open containers are closed in order and the result is flushed. A property name with no
  value gets nil, so the output stays valid MessagePack.
- Off: the whole unfinished root value is discarded (`discardFrom(outermostHeaderOffset)`)
  and complete root values before it are flushed. Emitting the enclosing containers with
  partial counts would produce a valid-looking value that differs from what was written,
  which is worse than emitting nothing.

Exceptions thrown mid-value leave the generator consistent, because every check (nesting
depth, value expected) runs before any state is changed.

### 2.6 Map keys

Jackson writes a map key through `writeName(String)`, or through `writePropertyId(long)` for
`Integer` and `Long` keys (and `Short` and `Byte`, whose key serializers `MessagePackMapper`
registers). The generator writes a name as a str and a property id as an int when integer
keys are enabled, otherwise as its decimal str. Every key is therefore a str or an int, which
the parser reads back as a property name, and no key can be a map, an array, binary or an
extension value. Any other key type gets its text from Jackson's key serializers, exactly as
for JSON.

A str on the wire is not enough on its own: the key must also turn back into its Java type,
and Jackson writes some keys (a map, a collection, a POJO with no String creator) with
`toString()` although nothing can read that back. `UnreadableKeyGuard`, a serializer modifier
`MessagePackMapper` registers, sees the key serializer Jackson picked for each key type and
replaces it with one that fails on write unless the mapper's own read side can build a key
deserializer for the type (`findKeyDeserializer` on a context from
`ObjectMapper._deserializationContext()`). That lookup is the one a read performs, so it
covers Jackson's built-in key types, enums, String creators, `@JsonDeserialize(keyUsing)` and
any module or `KeyDeserializer` registered on the mapper, with no list to maintain. That
lookup has no property, so `@JsonDeserialize(keyUsing)` on the map property itself is checked
when the refusing serializer is contextualized with that property, and the original key
serializer is handed back. A key serializer the user registered is left alone.

Each mapper gets its own guard, bound to it right after construction: `MessagePackMapper`
registers the guard's module in the one constructor every build path goes through, under a
fixed name so a rebuilt mapper replaces the previous guard instead of sharing it.

The guard runs when Jackson builds a key serializer, which a map serializer does once and then
holds, so it costs nothing per write. The lookup itself is not cached: it takes about 0.4 µs
per key type, paid when a mapper first writes a map with that key type.

## 3. Read path

### 3.1 Sources and buffering

```mermaid
flowchart TD
    A[byte array source] -->|no copy| R[MessagePackReader<br/>buf, pos, end]
    S[InputStream source] -->|allocReadIOBuffer| R
    R -->|ensure n| C{end - pos >= n?}
    C -->|yes| D[decode from buf]
    C -->|no, array| E[EOFException]
    C -->|no, stream| F[fillAtLeast n:<br/>move unread to front,<br/>read until n available]
    F -->|readAhead| G[read as much as fits]
    F -->|no readAhead| H[read exactly what is needed]
```

A byte-array source is decoded in place. A stream source borrows an 8000-byte buffer from
the `IOContext` and refills it on demand. `readAhead` is on unless `AUTO_CLOSE_SOURCE` is
disabled: then the caller may keep reading the stream after the parser is done, so the
reader must not consume bytes beyond the current value.

A payload larger than the buffer (a long string or binary) is read directly into its own
array with `readPayload`, never by growing the buffer.

### 3.2 Token state machine

`MessagePackParser._nextToken` decides what the next value means from the read context:

```mermaid
stateDiagram-v2
    [*] --> Root
    Root --> Value: any value
    Root --> InArray: array header (push context with count)
    Root --> InObject: map header (push context with count)
    InArray --> InArray: value / nested container
    InArray --> Parent: count reached → END_ARRAY, pop
    InObject --> ExpectValue: value in key position → PROPERTY_NAME
    ExpectValue --> InObject: value
    InObject --> Parent: count reached → END_OBJECT, pop
```

The read context knows the declared count of each container and reports END_ARRAY /
END_OBJECT when it is reached; there are no end markers in the stream. `isObjectValueSet`
(in an object and the last token was not PROPERTY_NAME) means the next value is a key.

Key handling by MessagePack type:

| Key type | Token | `currentName()` | Notes |
|---|---|---|---|
| str | PROPERTY_NAME | the string | canonicalized (3.3) |
| int / float / bool | PROPERTY_NAME | `String.valueOf` | `isCurrentFieldId()` tells a `KeyDeserializer` it was an integer |
| nil | PROPERTY_NAME | null | strict duplicate detection tracks a second nil key |
| bin | PROPERTY_NAME | UTF-8 decoding | raw bytes kept, `getBinaryValue()` returns them; not canonicalized |
| ext | PROPERTY_NAME | `toString()` of the deserialized value | |
| array / map | error | | no property name can represent it |

Values are decoded eagerly in `_nextToken` (numbers into the narrowest of int/long/BigInteger,
strings into a `String`), so the accessors only return fields. `nextToken()` after end of
input or after `close()` returns null and clears the current token.

A float keeps the width it had on the wire, as in Jackson's CBOR parser: a float32 is reported
as `NumberType.FLOAT` and `NumberTypeFP.FLOAT32`, so untyped binding gives a `Float`, and its
text is the float's own (`0.1`, not `0.10000000149011612`); a float64 is `DOUBLE` and
`DOUBLE64`. Both are held in one `double`, which represents every float exactly, so the numeric
conversions are shared.

### 3.3 Property-name canonicalization

Property names go through the same `ByteQuadsCanonicalizer` that Jackson's JSON, CBOR and
Smile parsers use. The factory owns a root table; each parser gets a child, which is merged
back into the root on close. A name's raw UTF-8 bytes are packed into 4-byte quads and looked
up before any decoding; a hit returns the existing `String`, a miss decodes once and adds it.
Values are never canonicalized. `TokenStreamFactory.Feature.CANONICALIZE_PROPERTY_NAMES`
turns it off.

Two edge cases:

- A short name's last quad is padded with 0xff bytes. 0xff never occurs in valid UTF-8, but
  the reader accepts malformed input, so a name that really contains 0xff could collide with
  a padded one. Such names are detected from the quads already computed and decoded without
  the table.
- A name longer than the whole read buffer is decoded like a string and kept out of the
  shared table, where it would only take up space.

Effect: `readPojoMsgpack` allocates 2024 bytes per operation against 2096 for Jackson's JSON
read of the same POJO (`jmh/results/2026-09-20-stage-d-name-canonicalization.md`).

## 4. Constraints and hostile input

`StreamReadConstraints` and `StreamWriteConstraints` from the factory are enforced:

| Constraint | Where |
|---|---|
| `maxStringLength` | string, binary and extension values: checked against the declared length before anything is allocated |
| `maxNameLength` | the same three in key position |
| `maxNestingDepth` (read) | on every array/map header |
| `maxNestingDepth` (write) | in `writeStartArray`/`writeStartObject`, before the context or the count is touched |
| `maxNumberLength` | not applicable, MessagePack numbers are fixed-size |

Rules the reader follows: a declared length is checked before allocating for it; a payload
from a stream over 256 KB gets its full size at once only if the stream reports that much as
`available()`, and otherwise an array that starts at 256 KB and doubles as data arrives, so a
short input cannot claim more memory than that; a declared
container count is never used to pre-size anything (a 5-byte input can claim 2^31 elements);
the reserved format byte 0xc1 and any format in the wrong position (a container as a key)
are reported as `StreamReadException`, never as an unchecked exception. Timestamp nanosecond
fields above 999999999 are rejected instead of being folded into the seconds, and so are
seconds beyond the range of `Instant`.
`HostileInputTest` pins these.

## 5. Format decisions

- **str8**: written for strings of 32 to 255 bytes unless `str8FormatSupport` is off, then
  str16. Readers accept both regardless.
- **Integer keys**: with `supportIntegerKeys`, `writePropertyId(long)` writes the key as an
  integer; otherwise as its decimal string. On the read side an integer key is always exposed
  as a string name with `isCurrentFieldId()` set.
- **BigInteger**: int64/uint64 when it fits, otherwise `IllegalArgumentException` (there is no
  bigger MessagePack integer). **BigDecimal**: written as an integer if it has no fraction,
  else as a double if that is exact, else `IllegalArgumentException`. The number of integer
  digits is checked before converting, so a huge exponent is never expanded.
  `MessagePackMapper.Builder.handleBigIntegerAndBigDecimalAsString()` switches both to strings.
- **Timestamps**: extension type -1 in the 32-, 64- or 96-bit form, the smallest that fits.
  `TimestampExtensionModule` maps `Instant`.
- **Other extension types**: `MessagePackExtensionType` (type byte plus payload), with
  `ExtensionTypeCustomDeserializers` for turning a type into a Java object on read.
- **Raw values**: MessagePack has no unencoded text to embed, so `writeRaw`, `writeRawValue`
  and `@JsonRawValue` write a string.
- **Null arguments**: `writeString(null)`, `writeNumber((BigInteger) null)` and the like
  write nil, as Jackson's own generators do.
- **Duplicate keys**: `STRICT_DUPLICATE_DETECTION` uses Jackson's `DupDetector` for names.
  The parser also tracks a nil key, which other writers can produce, with a flag; the
  generator never writes one. Distinct keys that print alike (`1` and `"1"`) collide, as in
  Jackson's CBOR generator.

## 6. Testing

- `MessagePackWriterTest` / `MessagePackReaderTest`: every value kind at every format
  boundary, compared byte for byte with msgpack-core's `MessagePacker` and decoded from its
  output, for both str8 settings and for array and stream sources.
- `MessagePackGeneratorTest` / `MessagePackParserTest`: the Jackson layer, including close
  semantics, contexts and the accessor contract.
- `MapKeyRoundTripTest`: each key type's wire type and round trip, with and without integer
  keys.
- `HostileInputTest`: inputs that claim huge sizes or depths must fail with a bounded, typed
  exception without allocating in proportion to the claim.
- `PropertyNameCanonicalizationTest`, `NestedUsageTest` (re-entrant `ObjectMapper` use on one
  thread), `NonAsciiTextTest` (the test JVM runs with a non-UTF-8 default charset so any
  charset-less conversion shows up).
- `MemoryLeakSoakTest` (`./gradlew soakTest -Psoak.seconds=120`, not part of `build`): four
  threads share one factory for the given time, every iteration using property names never
  seen before and values large enough to make the writer replace its pooled buffer, plus the
  abnormal close paths. The post-GC heap at the end must not exceed the post-GC heap after
  warm-up by more than 8 MB. Two minutes is about 2 million iterations and 50 million
  distinct names; the heap stays flat.
- Benchmarks: `./gradlew :jmh:jmh`, with `-PjmhIncludes=<regex>` and `-PjmhProfilers=gc`.
  Results and the reasoning behind each performance change are in `jmh/results/`.
