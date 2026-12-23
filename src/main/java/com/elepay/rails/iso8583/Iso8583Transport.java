package com.elepay.rails.iso8583;

import java.io.IOException;
import java.time.Duration;
import com.elepay.rails.iso8583.Iso8583Codec.Message;

/** A transport implementation must authenticate the peer and return only an exact correlated response. */
public interface Iso8583Transport extends AutoCloseable {
    Message exchange(Message request, BankProfile.Operation operation, Duration timeout) throws IOException;
    @Override default void close() {}
}
