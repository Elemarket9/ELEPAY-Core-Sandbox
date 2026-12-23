package com.elepay.rails.iso8583;

import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

/** Isolated loopback switch, never registered as a production bean. */
class Iso8583LinkTest {
    @Test void signsOnAndCorrelatesOutOfOrderResponses() throws Exception {
        var profile = BankFixture.profile(false,Framing.BINARY_2);
        var codec = profile.codec();
        var counter = new AtomicInteger();
        try (var server = new ServerSocket(0,1,InetAddress.getLoopbackAddress());
             var executor = Executors.newVirtualThreadPerTaskExecutor();
             var link = new PersistentIso8583Transport(() -> new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort()),
                     profile,()->decimal(counter.incrementAndGet(),6),Duration.ofSeconds(2),Duration.ofSeconds(30),4)) {
            var switchTask = executor.submit(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(4000);
                    Message sign = codec.readFrame(peer.getInputStream());
                    assertThat(sign.get(24)).isEqualTo(profile.signOn().function());
                    codec.writeFrame(peer.getOutputStream(),BankFixture.response(sign,profile.signOn(),"000"));
                    Message first=codec.readFrame(peer.getInputStream()), second=codec.readFrame(peer.getInputStream());
                    codec.writeFrame(peer.getOutputStream(),BankFixture.response(second,profile.enquiry(),"000"));
                    codec.writeFrame(peer.getOutputStream(),BankFixture.response(first,profile.enquiry(),"000"));
                }
                return null;
            });
            var first=new Message("1200",Map.of(11,"900001",24,"230",37,"000000000001"));
            var second=new Message("1200",Map.of(11,"900002",24,"230",37,"000000000002"));
            var a=executor.submit(() -> link.exchange(first,profile.enquiry(),Duration.ofSeconds(3)));
            var b=executor.submit(() -> link.exchange(second,profile.enquiry(),Duration.ofSeconds(3)));
            assertThat(a.get(5,TimeUnit.SECONDS).get(37)).isEqualTo(first.get(37));
            assertThat(b.get(5,TimeUnit.SECONDS).get(37)).isEqualTo(second.get(37));
            switchTask.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void heartbeatOnFullyLoadedLinkDoesNotDropInFlightBusiness() throws Exception {
        var profile = BankFixture.profile(false,Framing.BINARY_2);
        var codec = profile.codec();
        var counter = new AtomicInteger(500000);
        var echoes = new AtomicInteger();
        try (var server = new ServerSocket(0,1,InetAddress.getLoopbackAddress());
             var executor = Executors.newVirtualThreadPerTaskExecutor();
             // Capacity 1: the single business request occupies every slot while the heartbeat fires.
             var link = new PersistentIso8583Transport(() -> new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort()),
                     profile,()->decimal(counter.incrementAndGet(),6),Duration.ofSeconds(3),Duration.ofSeconds(1),1)) {
            var sw = executor.submit(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(6000);
                    var out = peer.getOutputStream();
                    Message sign = codec.readFrame(peer.getInputStream());
                    codec.writeFrame(out,BankFixture.response(sign,profile.signOn(),"000"));
                    while (true) {
                        Message req;
                        try { req = codec.readFrame(peer.getInputStream()); } catch (IOException closed) { return null; }
                        if (profile.echo().function().equals(req.get(24))) {
                            echoes.incrementAndGet();
                            synchronized (out) { codec.writeFrame(out,BankFixture.response(req,profile.echo(),"000")); }
                        } else {
                            executor.submit(() -> {
                                Thread.sleep(2500); // Slow bank: reply arrives after at least one heartbeat.
                                synchronized (out) { codec.writeFrame(out,BankFixture.response(req,profile.enquiry(),"000")); }
                                return null;
                            });
                        }
                    }
                }
            });
            var q = new Message("1200",Map.of(11,"900001",24,"230",37,"000000000001"));
            var reply = link.exchange(q,profile.enquiry(),Duration.ofSeconds(6));
            assertThat(reply.get(39)).isEqualTo("000");
            assertThat(echoes.get()).as("heartbeat still probes the busy link").isPositive();
            link.close();
            sw.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void wrongFunctionCannotCompleteWaiter() throws Exception {
        var profile=BankFixture.profile(true,Framing.ASCII_4); var codec=profile.codec();
        try(var server=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
            var executor=Executors.newVirtualThreadPerTaskExecutor();
            var link=new PersistentIso8583Transport(()->new Socket(InetAddress.getLoopbackAddress(),server.getLocalPort()),
                    profile,()->"000001",Duration.ofSeconds(1),Duration.ofSeconds(30),2)) {
            var sw=executor.submit(()->{
                try(var s=server.accept()){
                    var sign=codec.readFrame(s.getInputStream());
                    codec.writeFrame(s.getOutputStream(),BankFixture.response(sign,profile.signOn(),"000"));
                    var request=codec.readFrame(s.getInputStream());
                    var fields=new HashMap<>(request.fields()); fields.put(24,"240"); fields.put(39,"000");
                    codec.writeFrame(s.getOutputStream(),new Message("1210",fields));
                }
                return null;
            });
            var q=new Message("1200",Map.of(11,"900001",24,"230",37,"000000000001"));
            assertThatThrownBy(()->link.exchange(q,profile.enquiry(),Duration.ofSeconds(2))).isInstanceOf(IOException.class);
            sw.get(3,TimeUnit.SECONDS);
        }
    }
}
