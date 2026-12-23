package com.elepay.rails.iso8583;

import java.util.*;
import static com.elepay.rails.iso8583.Iso8583Codec.*;

/** Supplied by the contracted bank's ICD; no operational MTI, action code, or routing values have defaults. */
public record BankProfile(String railId, Map<String,String> institutions, String currency, String numericCurrency,
        Map<Integer, Field> fields, boolean hexBitmap, Framing framing, int maxFrame,
        Operation enquiry, Operation credit, Operation status, Operation signOn, Operation echo,
        String nameTag, String narrationTag, Map<String,String> requestTags) {
    public record Operation(String requestMti, String responseMti, String function,
                            Map<Integer,String> constants, Set<String> approved, Set<String> rejected) {
        public Operation {
            if (requestMti == null || !requestMti.matches("[0-9]{4}") || responseMti == null
                    || !responseMti.matches("[0-9]{4}") || requestMti.equals(responseMti)
                    || function == null || !function.matches("[0-9]{3}")) throw invalid();
            constants = Map.copyOf(constants);
            approved = Set.copyOf(approved);
            rejected = Set.copyOf(rejected);
            if (approved.isEmpty() || !Collections.disjoint(approved, rejected)
                    || approved.stream().anyMatch(s -> !s.matches("[0-9]{3}"))
                    || rejected.stream().anyMatch(s -> !s.matches("[0-9]{3}"))
                    || !Collections.disjoint(constants.keySet(), Set.of(4,7,11,12,24,33,37,39,48,49,103))) throw invalid();
        }
        public boolean matches(Message req, Message reply) {
            return responseMti.equals(reply.mti()) && function.equals(reply.get(24))
                    && Objects.equals(req.get(11), reply.get(11)) && Objects.equals(req.get(37), reply.get(37))
                    && reply.get(39) != null;
        }
    }
    public BankProfile {
        if (railId == null || !railId.matches("[a-z][a-z0-9-]{2,39}") || Set.of("bank","custodian","sandbox","none").contains(railId)
                || !"GHS".equals(currency) || !"936".equals(numericCurrency)
                || nameTag == null || !nameTag.matches("[A-Z0-9]{3}")
                || narrationTag == null || !narrationTag.matches("[A-Z0-9]{3}") || nameTag.equals(narrationTag)) throw invalid();
        institutions = Map.copyOf(institutions);
        fields = Map.copyOf(fields);
        requestTags = Map.copyOf(requestTags);
        if (institutions.keySet().stream().map(s -> s.toLowerCase(Locale.ROOT)).distinct().count() != institutions.size() || institutions.isEmpty() || institutions.keySet().stream().anyMatch(s -> !s.matches("[A-Za-z0-9_-]{2,20}"))
                || institutions.values().stream().anyMatch(s -> !s.matches("[0-9]{2,11}"))
                || new HashSet<>(institutions.values()).size() != institutions.size()
                || requestTags.containsKey(nameTag) || requestTags.containsKey(narrationTag)) throw invalid();
        tlv(requestTags);
        if (Set.of(enquiry.function(), credit.function(), status.function(), signOn.function(), echo.function()).size() != 5) throw invalid();
        Iso8583Codec codec = new Iso8583Codec(fields,hexBitmap,framing,maxFrame);
        for (Operation op : List.of(enquiry, credit, status, signOn, echo)) {
            Map<Integer,String> sample = new HashMap<>(op.constants());
            sample.put(11,"123456"); sample.put(24,op.function());
            codec.encode(new Message(op.requestMti(),sample));
            for (String code : op.approved()) codec.encode(new Message(op.responseMti(), Map.of(11,"123456",24,op.function(),39,code)));
        }
        for (int de : List.of(4,7,11,12,24,32,33,37,39,48,49,102,103))
            if (!fields.containsKey(de)) throw invalid();
        for (int[] required : new int[][]{{4,12},{7,10},{11,6},{12,12},{24,3},{39,3},{49,3}})
            if (!fields.get(required[0]).equals(new Field(required[1],0,true))) throw invalid();
        if (!fields.get(37).equals(new Field(12,0,false)) || fields.get(48).numeric()
                || !credit.constants().containsKey(32) || !credit.constants().containsKey(102)) throw invalid();
    }
    /** Stable binding of the operational contract; changing it requires resolving old correlations first. */
    String contractIdentity() {
        var parts = new ArrayList<String>(List.of(railId, currency, numericCurrency, Boolean.toString(hexBitmap),
                framing.name(), Integer.toString(maxFrame), nameTag, narrationTag));
        new TreeMap<>(institutions).forEach((k,v) -> parts.add("institution:"+k+"="+v));
        new TreeMap<>(fields).forEach((k,v) -> parts.add("field:"+k+"="+v));
        for (var op : List.of(enquiry,credit,status,signOn,echo)) {
            parts.add(op.requestMti()+":"+op.responseMti()+":"+op.function());
            new TreeMap<>(op.constants()).forEach((k,v) -> parts.add("constant:"+k+"="+v));
            parts.add("approved:"+new TreeSet<>(op.approved()));
            parts.add("rejected:"+new TreeSet<>(op.rejected()));
        }
        new TreeMap<>(requestTags).forEach((k,v)->parts.add("tag:"+k+"="+v));
        return parts.stream().map(s -> s.length()+":"+s).collect(java.util.stream.Collectors.joining());
    }
    public Iso8583Codec codec() { return new Iso8583Codec(fields,hexBitmap,framing,maxFrame); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid bank ICD profile"); }
}
