# Changelog

## 3.0.1

### Security

- A tiny stream claiming a huge payload no longer makes the reader allocate about 100 MB.
- A `BigDecimal` with a huge exponent is rejected without expanding its digits.

### Fixed

- `writeRawValue()` and `@JsonRawValue` write valid output.
- A timestamp outside the range of `Instant` is reported as a `JacksonException`.

### Changed

- `jackson-databind` is updated from 3.1.2 to 3.3.1.

## 3.0.0

First release for Jackson 3, with its own MessagePack encoder and decoder.
