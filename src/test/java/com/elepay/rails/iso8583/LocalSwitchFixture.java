package com.elepay.rails.iso8583;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

/** Test classpath only. A fictional switch with synthetic accounts, no external connections or real money. */
public final class LocalSwitchFixture {
    private LocalSwitchFixture() {}
    public static void main(String[] args) throws Exception {
        var p=BankFixture.profile(false,Framing.BINARY_2);
        var codec=p.codec();
        Map<String,Message> credited=new ConcurrentHashMap<>();
        try (var server=new ServerSocket(9583); var workers=Executors.newVirtualThreadPerTaskExecutor()) {
            while (true) {
                Socket client=server.accept();
                workers.submit(()->{
                    try(client) {
                        while(true) {
                            Message req=codec.readFrame(client.getInputStream());
                            var f=new HashMap<>(req.fields());
                            BankProfile.Operation op;
                            if(p.signOn().function().equals(req.get(24))) op=p.signOn();
                            else if(p.echo().function().equals(req.get(24))) op=p.echo();
                            else if(p.enquiry().function().equals(req.get(24))) op=p.enquiry();
                            else if(p.credit().function().equals(req.get(24))) op=p.credit();
                            else if(p.status().function().equals(req.get(24))) op=p.status();
                            else return;
                            f.put(39,"000");
                            if(op==p.enquiry()) {
                                if(!"1234567890".equals(req.get(103))) f.put(39,"114");
                                else f.put(48,tlv(Map.of("P10","SYNTHETIC TEST USER")));
                            }
                            if(op==p.credit()) {
                                credited.putIfAbsent(req.get(37),req);
                                // Ambiguous reply, but the fixture records the credit so TSQ can find it.
                                if("1234567891".equals(req.get(103))) f.put(39,"911");
                                if("1234567892".equals(req.get(103))) {
                                    var delay=new Message(op.responseMti(),f);
                                    workers.submit(()->{
                                        try { Thread.sleep(35000); synchronized(client) { codec.writeFrame(client.getOutputStream(),delay); } }
                                        catch(Exception ignored) {}
                                    });
                                    continue;
                                }
                            }
                            if(op==p.status()) {
                                Message original=credited.get(req.get(37));
                                if(original==null) f.put(39,"911"); // Not a terminal failure.
                                else for(int field:List.of(4,33,49,103)) f.put(field,original.get(field));
                            }
                            synchronized(client) { codec.writeFrame(client.getOutputStream(),new Message(op.responseMti(),f)); }
                        }
                    } catch(Exception ignored) { /* fixture closes malformed/disconnected test links */ }
                });
            }
        }
    }
}
