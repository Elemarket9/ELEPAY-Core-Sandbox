package com.elepay.rails.iso8583;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

class Iso8583CodecTest {
    @Test void frameRoundTripAllFormatsAndSecondaryBitmap() throws Exception {
        Message msg = new Message("1200",Map.of(3,"300000",11,"012345",37,"000000000ABC",48,tlv(Map.of("P10","TEST USER")),103,"01234567"));
        for (boolean hex : List.of(true,false)) for (Framing framing : Framing.values()) {
            var codec=BankFixture.profile(hex,framing).codec();
            var out=new ByteArrayOutputStream();
            codec.writeFrame(out,msg);
            assertThat(codec.readFrame(new ByteArrayInputStream(out.toByteArray()))).isEqualTo(msg);
            byte[] b=codec.encode(msg);
            assertThatThrownBy(() -> codec.decode(Arrays.copyOf(b,b.length-1))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> codec.decode(Arrays.copyOf(b,b.length+1))).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void rejectsAmbiguousAndMalformedFields() {
        var codec=BankFixture.profile(true,Framing.ASCII_4).codec();
        assertThatThrownBy(() -> parseTlv("P10001AP10001B")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parseTlv("P10009A")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parseTlv("P10001AX")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tlv(Map.of("P10","é"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new Message("1200",Map.of(11,"0012")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.encode(new Message("1200",Map.of(64,"00000000")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> decimal(1_000_000_000_000L,12)).isInstanceOf(IllegalArgumentException.class);
    }
}
