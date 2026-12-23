package com.elepay.rails.iso8583;

import java.net.Socket;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

/** One authenticated, signed-on link per configured route. No automatic retransmission of business messages. */
public final class PersistentIso8583Transport implements Iso8583Transport {
    @FunctionalInterface public interface Connector { Socket connect() throws IOException; }
    private record Key(String stan, String rrn) {}
    private record Waiter(Message request, BankProfile.Operation operation, CompletableFuture<Message> result) {}
    private final Connector connector;
    private final BankProfile profile;
    private final Iso8583Codec codec;
    private final Supplier<String> networkStan;
    private final Duration linkTimeout;
    private final Semaphore slots;
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private final Object lifecycle = new Object();
    private volatile Link active;
    private volatile boolean closed;

    private final class Link {
        final Socket socket;
        final Map<Key,Waiter> pending = new ConcurrentHashMap<>();
        final Semaphore writer = new Semaphore(1);
        Link(Socket socket) { this.socket = socket; }
    }

    public PersistentIso8583Transport(Connector connector, BankProfile profile, Supplier<String> networkStan,
                                      Duration linkTimeout, Duration heartbeat, int capacity) {
        this.connector = Objects.requireNonNull(connector);
        this.profile = Objects.requireNonNull(profile);
        this.codec = profile.codec();
        this.networkStan = Objects.requireNonNull(networkStan);
        this.linkTimeout = linkTimeout;
        if (linkTimeout.toMillis() < 1 || linkTimeout.toSeconds() > 30 || heartbeat.toMillis() < 1000
                || heartbeat.toSeconds() > 120 || capacity < 1 || capacity > 1000) throw new IllegalArgumentException("Invalid link bounds");
        slots = new Semaphore(capacity);
        timer.scheduleWithFixedDelay(this::heartbeat, heartbeat.toMillis(), heartbeat.toMillis(), TimeUnit.MILLISECONDS);
    }
    private Message networkMessage(BankProfile.Operation operation) {
        Map<Integer,String> fields = new HashMap<>(operation.constants());
        fields.put(11, networkStan.get());
        fields.put(24, operation.function());
        return new Message(operation.requestMti(), fields);
    }
    private Link link() throws IOException {
        synchronized (lifecycle) {
            if (closed) throw failure();
            if (active != null) return active;
            Socket s = connector.connect();
            boolean ready = false;
            try {
                var watchdog = timer.schedule(() -> closeSocket(s), linkTimeout.toMillis(), TimeUnit.MILLISECONDS);
                try {
                    s.setSoTimeout(Math.toIntExact(linkTimeout.toMillis()));
                    Message sign = networkMessage(profile.signOn());
                    codec.writeFrame(s.getOutputStream(), sign);
                    Message reply = codec.readFrame(s.getInputStream());
                    if (!profile.signOn().matches(sign,reply) || !profile.signOn().approved().contains(reply.get(39))) throw failure();
                    s.setSoTimeout(0);
                } finally { watchdog.cancel(false); }
                Link l = new Link(s);
                active = l;
                Thread.startVirtualThread(() -> read(l));
                ready = true;
                return l;
            } finally { if (!ready) closeSocket(s); }
        }
    }
    @Override public Message exchange(Message request, BankProfile.Operation operation, Duration timeout) throws IOException {
        if (timeout.toMillis() < 1 || timeout.toSeconds() > 60 || !slots.tryAcquire()) throw failure();
        try {
            // Encode and validate before allocating a pending slot or sending anything.
            codec.encode(request);
            long deadline = System.nanoTime() + timeout.toNanos();
            return send(link(), request, operation, deadline);
        } finally { slots.release(); }
    }
    /** Sends on one specific link. Callers own any capacity accounting. */
    private Message send(Link l, Message request, BankProfile.Operation operation, long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw failure();
        Key key = key(request);
        Waiter waiter = new Waiter(request, operation, new CompletableFuture<>());
        if (l.pending.putIfAbsent(key, waiter) != null) throw failure();
        ScheduledFuture<?> watchdog = timer.schedule(() -> {
            if (l.pending.remove(key, waiter)) {
                waiter.result().completeExceptionally(failure());
                disconnect(l);
            }
        }, left, TimeUnit.NANOSECONDS);
        try {
            if (!l.writer.tryAcquire(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS)) throw failure();
            try {
                if (active != l || waiter.result().isDone()) throw failure();
                codec.writeFrame(l.socket.getOutputStream(),request);
            } finally { l.writer.release(); }
            return waiter.result().get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disconnect(l);
            throw failure();
        } catch (IOException | ExecutionException | TimeoutException e) {
            disconnect(l);
            throw failure();
        } finally {
            watchdog.cancel(false);
            l.pending.remove(key,waiter);
        }
    }
    private void read(Link l) {
        try {
            while (active == l) {
                Message reply = codec.readFrame(l.socket.getInputStream());
                Key k = key(reply);
                Waiter w = l.pending.get(k);
                if (w == null) continue; // Not an authoritative reply to any current request.
                if (!w.operation().matches(w.request(),reply)) { disconnect(l); return; }
                if (l.pending.remove(k,w)) w.result().complete(reply);
            }
        } catch (IOException | RuntimeException e) { disconnect(l); }
    }
    private void heartbeat() {
        Link l = active;
        if (l == null || closed) return;
        try {
            // Probe this exact link outside the business capacity pool: a busy link must not be dropped
            // because every slot is in use, and a heartbeat must never open a new link by itself.
            // scheduleWithFixedDelay runs one heartbeat at a time, so this adds at most one frame in flight.
            Message m = networkMessage(profile.echo());
            codec.encode(m);
            Message reply = send(l,m,profile.echo(),System.nanoTime()+linkTimeout.toNanos());
            if (!profile.echo().approved().contains(reply.get(39))) disconnect(l);
        } catch (Exception e) { disconnect(l); }
    }
    private void disconnect(Link l) {
        // Close before taking the lifecycle lock so a blocked writer is interrupted.
        closeSocket(l.socket);
        synchronized (lifecycle) { if (active == l) active = null; }
        l.pending.forEach((k,w) -> { if (l.pending.remove(k,w)) w.result().completeExceptionally(failure()); });
    }
    private static Key key(Message m) {
        String stan = m.get(11);
        if (stan == null || !stan.matches("[0-9]{6}")) throw new IllegalArgumentException("Missing ISO STAN");
        return new Key(stan,m.get(37));
    }
    private static IOException failure() { return new IOException("Bank link unavailable or response not correlated"); }
    private static void closeSocket(Socket s) { try { s.close(); } catch (IOException ignored) {} }
    /** Whether a signed-on session to the bank is open now (read-only, for operations). */
    public boolean connected() { return !closed && active != null; }
    @Override public void close() {
        Link l;
        synchronized (lifecycle) { closed = true; l = active; }
        if (l != null) disconnect(l);
        timer.shutdownNow();
    }
}
