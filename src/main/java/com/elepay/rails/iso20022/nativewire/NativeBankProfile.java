package com.elepay.rails.iso20022.nativewire;

import java.nio.file.*;
import java.util.*;
import javax.xml.validation.Schema;
import org.w3c.dom.Element;

/** The bank's reviewed profile supplies XSDs, templates, exact namespaces and direct-child field paths. */
public record NativeBankProfile(String railId,String institution,String localMember,String partnerMember,
        String wrapperNamespace,String wrapperName,XmlSpec header,Map<String,XmlSpec> messages,
        Map<String,String> endpoints,Set<String> definitiveNameRejections,Set<String> recallAccepted,
        Set<String> recallRejected,Set<String> definitiveCreditRejections) {
    public record XmlSpec(String version,String namespace,String xsdFile,String templateFile,Map<String,String> fields) {
        public XmlSpec {
            if(version==null || !version.matches("[a-z]+\\.[0-9]{3}\\.[0-9]{3}\\.[0-9]{2}")
                    || namespace==null || !namespace.equals("urn:iso:std:iso:20022:tech:xsd:"+version)
                    || xsdFile==null) throw new IllegalArgumentException("Invalid ISO profile document");
            fields=Map.copyOf(fields);
            if(new HashSet<>(fields.values()).size()!=fields.size())throw new IllegalArgumentException("Duplicate ISO field binding");
        }
    }
    public NativeBankProfile {
        if(railId==null || !railId.matches("[a-z][a-z0-9-]{2,39}") ||
                Set.of("bank","custodian","sandbox","none").contains(railId) || institution==null ||
                !institution.matches("[A-Za-z0-9_-]{2,20}") || localMember==null || localMember.isBlank()
                || partnerMember==null || partnerMember.isBlank() || localMember.equals(partnerMember)) throw new IllegalArgumentException("Invalid native bank identity");
        messages=Map.copyOf(messages);endpoints=Map.copyOf(endpoints);
        definitiveNameRejections=Set.copyOf(definitiveNameRejections);
        recallAccepted=Set.copyOf(recallAccepted);recallRejected=Set.copyOf(recallRejected);
        definitiveCreditRejections=Set.copyOf(definitiveCreditRejections);
        if(!Collections.disjoint(recallAccepted,recallRejected) || !header.version().startsWith("head.001."))
            throw new IllegalArgumentException("Ambiguous ISO status profile");
        Map<String,String> required=Map.of("acmt023","acmt.023.","acmt024","acmt.024.","pacs008","pacs.008.","pacs002","pacs.002.",
                "pacs028","pacs.028.","camt056","camt.056.","camt029","camt.029.","pacs004","pacs.004.","returnStatus","pacs.002.");
        for(var e:required.entrySet())if(messages.get(e.getKey())==null || !messages.get(e.getKey()).version().startsWith(e.getValue()))throw new IllegalArgumentException("Missing ISO message profile");
        Map<String,Set<String>> bindings=Map.of(
            "acmt023",Set.of("messageId","institution","account"),
            "acmt024",Set.of("originalMessageId","institution","account","verified","name","reason"),
            "pacs008",Set.of("messageId","endToEndId","txId","institution","account","amount","currency","beneficiary","narration"),
            "pacs028",Set.of("messageId","originalEndToEndId","originalTxId","institution","amount","currency"),
            "pacs002",Set.of("originalEndToEndId","originalTxId","institution","account","amount","currency","status","reason"),
            "camt056",Set.of("messageId","caseId","originalEndToEndId","originalTxId","institution","amount","currency","reason","narrative"),
            "camt029",Set.of("caseId","originalEndToEndId","originalTxId","institution","status"),
            "pacs004",Set.of("returnId","originalEndToEndId","originalTxId","institution","amount","currency","reason"),
            "returnStatus",Set.of("originalEndToEndId","originalTxId","institution","amount","currency","status"));
        for(var e:bindings.entrySet())if(!messages.get(e.getKey()).fields().keySet().containsAll(e.getValue()))throw new IllegalArgumentException("Missing required canonical ISO binding");
        if(!header.fields().keySet().equals(Set.of("sender","recipient","messageId","messageType","createdAt"))||header.templateFile()==null)
            throw new IllegalArgumentException("Missing canonical BAH binding");
        for(String op:List.of("acmt023","pacs008","pacs028","camt056"))
            if(endpoints.get(op)==null||messages.get(op).templateFile()==null)throw new IllegalArgumentException("Missing native operation contract");
    }
    static String load(Path directory,String relative,int limit) throws java.io.IOException {
        Path root=directory.toRealPath(),file=root.resolve(relative).toRealPath();
        if(!file.startsWith(root)||Files.size(file)>limit||!Files.isRegularFile(file))throw new IllegalArgumentException("Invalid profile file");
        return Files.readString(file);
    }
    record Loaded(XmlSpec spec,Schema schema,String template,String xsd) {
        Element document(Map<String,String> values) {
            if(template==null)throw new IllegalArgumentException("No outbound message template");
            var e=SignedIsoEnvelope.parse(template).getDocumentElement();
            if(!spec.namespace().equals(e.getNamespaceURI()))throw new IllegalArgumentException("Invalid document namespace");
            spec.fields().forEach((name,path)->{
                String value=values.get(name);
                if(value==null)throw new IllegalArgumentException("Missing canonical message field");
                SignedIsoEnvelope.field(e,path,value);
            });
            return e;
        }
        String read(Element e,String name) {
            String path=spec.fields().get(name);
            if(path==null)throw new IllegalArgumentException("Missing response binding");
            return SignedIsoEnvelope.field(e,path);
        }
        String optional(Element e,String name) {
            if(!spec.fields().containsKey(name))return null;
            return read(e,name);
        }
    }
    static Loaded load(Path dir,XmlSpec s)throws java.io.IOException {
        String xsd=load(dir,s.xsdFile(),2*1024*1024);
        String template=s.templateFile()==null?null:load(dir,s.templateFile(),SignedIsoEnvelope.MAX_BYTES);
        var loaded=new Loaded(s,SignedIsoEnvelope.schema(xsd),template,xsd);
        if(template!=null) {
            var e=SignedIsoEnvelope.parse(template).getDocumentElement();
            if(!s.namespace().equals(e.getNamespaceURI()))throw new IllegalArgumentException("Template namespace mismatch");
            s.fields().values().forEach(path->SignedIsoEnvelope.validatePath(e,path));
        }
        return loaded;
    }
}
