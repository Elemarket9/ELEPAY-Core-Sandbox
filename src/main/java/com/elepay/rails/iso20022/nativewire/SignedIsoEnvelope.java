package com.elepay.rails.iso20022.nativewire;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.crypto.dsig.*;
import javax.xml.crypto.dsig.dom.*;
import javax.xml.crypto.dsig.spec.*;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.*;
import javax.xml.validation.*;
import org.w3c.dom.*;
import org.xml.sax.InputSource;

/** Strict XML envelope: no XPath transforms, no external URI, no trust from attacker-supplied KeyInfo. */
public final class SignedIsoEnvelope {
    public static final int MAX_BYTES=512*1024;
    private static final String DS=XMLSignature.XMLNS;
    private final String wrapperNs,wrapperLocal,headerNs;
    private final Schema headerSchema;
    private final PrivateKey signer;
    private final PublicKey partner;
    private java.security.cert.X509Certificate partnerCertificate;
    public record Verified(Element header,Element document) {}
    public SignedIsoEnvelope(String wrapperNs,String wrapperLocal,String headerNs,Schema headerSchema,
                             PrivateKey signer,PublicKey partner) {
        this.wrapperNs=Objects.requireNonNull(wrapperNs);this.wrapperLocal=Objects.requireNonNull(wrapperLocal);
        this.headerNs=Objects.requireNonNull(headerNs);this.headerSchema=Objects.requireNonNull(headerSchema);
        this.signer=Objects.requireNonNull(signer);this.partner=Objects.requireNonNull(partner);
        if (!wrapperLocal.matches("[A-Za-z_][A-Za-z0-9_.-]*") || wrapperNs.isBlank() || headerNs.isBlank())
            throw invalid();
    }
    public SignedIsoEnvelope(String wrapperNs,String wrapperLocal,String headerNs,Schema headerSchema,
                             PrivateKey signer,java.security.cert.X509Certificate partner) {
        this(wrapperNs,wrapperLocal,headerNs,headerSchema,signer,partner.getPublicKey());
        this.partnerCertificate=partner;
    }
    public String sign(Element header,Element document,Schema documentSchema) {
        try {
            Document out=parse("<w:"+wrapperLocal+" xmlns:w=\""+escapeNs(wrapperNs)+"\"/>");
            Element root=out.getDocumentElement();
            Element hdr=(Element)out.importNode(header,true);
            Element doc=(Element)out.importNode(document,true);
            root.appendChild(hdr);root.appendChild(doc);
            if (!headerNs.equals(hdr.getNamespaceURI()) || !"AppHdr".equals(hdr.getLocalName())
                    || !"Document".equals(doc.getLocalName()) || root.getElementsByTagNameNS(DS,"Signature").getLength()!=0) throw invalid();
            Element signatureContainer=child(hdr,"Sgntr",true);
            if (signatureContainer==null) {
                signatureContainer=out.createElementNS(headerNs,"Sgntr");
                hdr.appendChild(signatureContainer);
            }
            if (signatureContainer.hasChildNodes() && !signatureContainer.getTextContent().isBlank()) throw invalid();
            XMLSignatureFactory factory=XMLSignatureFactory.getInstance("DOM");
            String method=switch(signer.getAlgorithm()) {
                case "RSA" -> SignatureMethod.RSA_SHA256;
                case "EC" -> SignatureMethod.ECDSA_SHA256;
                default -> throw invalid();
            };
            Reference ref=factory.newReference("",factory.newDigestMethod(DigestMethod.SHA256,null),
                    List.of(factory.newTransform(Transform.ENVELOPED,(TransformParameterSpec)null),
                            factory.newTransform(CanonicalizationMethod.EXCLUSIVE,(TransformParameterSpec)null)),null,null);
            var info=factory.newSignedInfo(factory.newCanonicalizationMethod(CanonicalizationMethod.EXCLUSIVE,
                    (C14NMethodParameterSpec)null),factory.newSignatureMethod(method,null),List.of(ref));
            DOMSignContext context=new DOMSignContext(signer,signatureContainer);
            context.setDefaultNamespacePrefix("ds");
            factory.newXMLSignature(info,null).sign(context);
            validate(headerSchema,hdr); validate(documentSchema,doc);
            return serialize(out);
        } catch(Exception e) { throw invalid(); }
    }
    public Verified verify(String text,Schema documentSchema,String documentNs) {
        try {
            if(partnerCertificate!=null)partnerCertificate.checkValidity();
            Document d=parse(text);Element root=d.getDocumentElement();
            if (!wrapperNs.equals(root.getNamespaceURI()) || !wrapperLocal.equals(root.getLocalName())) throw invalid();
            List<Element> children=children(root);
            if (children.size()!=2) throw invalid();
            Element hdr=children.get(0),doc=children.get(1);
            if (!headerNs.equals(hdr.getNamespaceURI()) || !"AppHdr".equals(hdr.getLocalName())
                    || !documentNs.equals(doc.getNamespaceURI()) || !"Document".equals(doc.getLocalName())) throw invalid();
            Element sg=child(hdr,"Sgntr",false);
            List<Element> signatures=children(sg);
            if (signatures.size()!=1 || !DS.equals(signatures.getFirst().getNamespaceURI())
                    || !"Signature".equals(signatures.getFirst().getLocalName()) ||
                    root.getElementsByTagNameNS(DS,"Signature").getLength()!=1) throw invalid();
            DOMValidateContext ctx=new DOMValidateContext(partner,signatures.getFirst());
            ctx.setProperty("org.jcp.xml.dsig.secureValidation",Boolean.TRUE);
            XMLSignatureFactory f=XMLSignatureFactory.getInstance("DOM");
            // The sole permitted reference is the entire XML document, minus this enveloped signature.
            var sig=f.unmarshalXMLSignature(ctx);
            var info=sig.getSignedInfo();
            if (!CanonicalizationMethod.EXCLUSIVE.equals(info.getCanonicalizationMethod().getAlgorithm()) ||
                    !Set.of(SignatureMethod.RSA_SHA256,SignatureMethod.ECDSA_SHA256).contains(info.getSignatureMethod().getAlgorithm())
                    || info.getReferences().size()!=1) throw invalid();
            Reference ref=info.getReferences().getFirst();
            if (!"".equals(ref.getURI()) || !DigestMethod.SHA256.equals(ref.getDigestMethod().getAlgorithm()) ||
                    !ref.getTransforms().stream().map(Transform::getAlgorithm).toList()
                      .equals(List.of(Transform.ENVELOPED,CanonicalizationMethod.EXCLUSIVE)) || !sig.getObjects().isEmpty())
                throw invalid();
            var dereferencer=f.getURIDereferencer();
            ctx.setURIDereferencer((uri,context)->{
                if (!"".equals(uri.getURI())) throw new javax.xml.crypto.URIReferenceException("External reference prohibited");
                return dereferencer.dereference(uri,context);
            });
            if (!sig.validate(ctx)) throw invalid();
            validate(headerSchema,hdr);validate(documentSchema,doc);
            return new Verified(hdr,doc);
        } catch(Exception e) { throw invalid(); }
    }
    public static Document parse(String xml) {
        if(xml==null || xml.length()>MAX_BYTES || xml.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES) throw invalid();
        try {
            DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);f.setXIncludeAware(false);f.setExpandEntityReferences(false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
            f.setFeature("http://xml.org/sax/features/external-general-entities",false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            var b=f.newDocumentBuilder();b.setErrorHandler(null);
            return b.parse(new InputSource(new StringReader(xml)));
        } catch(Exception e) { throw invalid(); }
    }
    public static Schema schema(String xsd) {
        if(xsd==null || xsd.length()>2*1024*1024) throw invalid();
        try {
            SchemaFactory f=SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
            f.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            return f.newSchema(new StreamSource(new StringReader(xsd)));
        }catch(Exception e){throw invalid();}
    }
    private static void validate(Schema schema,Element element) throws Exception {
        Validator v=schema.newValidator();v.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,"");
        v.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");v.validate(new DOMSource(element));
    }
    public static Element at(Element root,String path) {
        Element e=root;
        if(path==null || !path.matches("[A-Za-z_][A-Za-z0-9_.-]*(/[A-Za-z_][A-Za-z0-9_.-]*)*")) throw invalid();
        for(String name:path.split("/")) e=child(e,name,false);
        return e;
    }
    private static Attr attribute(Element root,String path) {
        int sep=path.lastIndexOf("/@");
        if(sep<0)return null;
        String name=path.substring(sep+2);
        if(!name.matches("[A-Za-z_][A-Za-z0-9_.-]*") || "xmlns".equals(name))throw invalid();
        Attr attr=at(root,path.substring(0,sep)).getAttributeNodeNS(null,name);
        if(attr==null)throw invalid();
        return attr;
    }
    static void validatePath(Element root,String path) {
        if(attribute(root,path)==null && !children(at(root,path)).isEmpty())throw invalid();
    }
    public static void field(Element root,String path,String value) {
        if(value==null || value.length()>4096 || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        Attr attr=attribute(root,path);
        if(attr!=null){attr.setValue(value);return;}
        Element e=at(root,path);
        if(!children(e).isEmpty())throw invalid();
        e.setTextContent(value);
    }
    public static String field(Element root,String path) {
        Attr attr=attribute(root,path);
        String value;
        if(attr!=null)value=attr.getValue();
        else {Element e=at(root,path);if(!children(e).isEmpty())throw invalid();value=e.getTextContent();}
        if(value==null || value.isBlank() || value.length()>4096 || value.codePoints().anyMatch(Character::isISOControl))throw invalid();
        return value;
    }
    private static Element child(Element parent,String name,boolean optional) {
        Element found=null;
        for(Element e:children(parent)) if(name.equals(e.getLocalName())) {
            if(found!=null || !Objects.equals(parent.getNamespaceURI(),e.getNamespaceURI())) throw invalid();
            found=e;
        }
        if(found==null&&!optional)throw invalid();return found;
    }
    private static List<Element> children(Element e) {
        var out=new ArrayList<Element>();
        for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling()) if(n instanceof Element el)out.add(el);
        return out;
    }
    private static String serialize(Document d)throws TransformerException {
        TransformerFactory f=TransformerFactory.newInstance();f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET,"");
        var transformer=f.newTransformer();transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION,"yes");
        var w=new StringWriter();transformer.transform(new DOMSource(d),new StreamResult(w));
        String s=w.toString();if(s.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)throw invalid();return s;
    }
    private static String escapeNs(String s) {
        if(!s.matches("[A-Za-z0-9:/._-]+"))throw invalid();return s;
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid authenticated ISO 20022 envelope or profile");}
}
