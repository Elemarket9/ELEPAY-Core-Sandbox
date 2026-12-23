package com.elepay.rails.iso20022.nativewire;

import static org.assertj.core.api.Assertions.*;
import java.security.*;
import org.junit.jupiter.api.*;
import org.w3c.dom.Element;

class SignedIsoEnvelopeTest {
    private static final String H="urn:iso:std:iso:20022:tech:xsd:head.001.001.02";
    private static final String D="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08";
    private static final String HX="""
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" targetNamespace="%s" elementFormDefault="qualified">
         <xs:element name="AppHdr"><xs:complexType><xs:sequence>
           <xs:element name="MsgId" type="xs:string"/>
           <xs:element name="Sgntr"><xs:complexType><xs:sequence><xs:any namespace="http://www.w3.org/2000/09/xmldsig#" processContents="skip"/></xs:sequence></xs:complexType></xs:element>
         </xs:sequence></xs:complexType></xs:element>
        </xs:schema>
        """.formatted(H);
    private static final String DX="""
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" targetNamespace="%s" elementFormDefault="qualified">
         <xs:element name="Document"><xs:complexType><xs:sequence>
          <xs:element name="Amt"><xs:complexType><xs:simpleContent><xs:extension base="xs:decimal">
           <xs:attribute name="Ccy" type="xs:string" use="required"/>
          </xs:extension></xs:simpleContent></xs:complexType></xs:element>
         </xs:sequence></xs:complexType></xs:element>
        </xs:schema>
        """.formatted(D);
    private static KeyPair bank,other;
    @BeforeAll static void keys()throws Exception{
        var g=KeyPairGenerator.getInstance("RSA");g.initialize(2048);bank=g.generateKeyPair();other=g.generateKeyPair();
    }
    private SignedIsoEnvelope envelope(PublicKey key){return new SignedIsoEnvelope("urn:test:wrapper","Envelope",H,SignedIsoEnvelope.schema(HX),bank.getPrivate(),key);}
    private static Element header(){return SignedIsoEnvelope.parse("<AppHdr xmlns=\""+H+"\"><MsgId>abc</MsgId><Sgntr/></AppHdr>").getDocumentElement();}
    private static Element doc(){return SignedIsoEnvelope.parse("<Document xmlns=\""+D+"\"><Amt Ccy=\"GHS\">10.00</Amt></Document>").getDocumentElement();}
    @Test void signedWholeEnvelopeAndCurrencyAttribute() {
        var e=envelope(bank.getPublic());var doc=doc();
        SignedIsoEnvelope.field(doc,"Amt/@Ccy","GHS");SignedIsoEnvelope.field(doc,"Amt","20.00");
        var xml=e.sign(header(),doc,SignedIsoEnvelope.schema(DX));
        var verified=e.verify(xml,SignedIsoEnvelope.schema(DX),D);
        assertThat(SignedIsoEnvelope.field(verified.document(),"Amt")).isEqualTo("20.00");
        assertThat(SignedIsoEnvelope.field(verified.document(),"Amt/@Ccy")).isEqualTo("GHS");
        assertThatThrownBy(()->e.verify(xml.replace("20.00","21.00"),SignedIsoEnvelope.schema(DX),D)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->e.verify(xml.replace("GHS","USD"),SignedIsoEnvelope.schema(DX),D)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->envelope(other.getPublic()).verify(xml,SignedIsoEnvelope.schema(DX),D)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->e.verify(xml.replace("</w:Envelope>","<Document xmlns=\""+D+"\"><Amt Ccy=\"GHS\">1</Amt></Document></w:Envelope>"),SignedIsoEnvelope.schema(DX),D)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void schemaAndExternalEntityFailClosed() {
        var e=envelope(bank.getPublic());var doc=doc();
        SignedIsoEnvelope.field(doc,"Amt","invalid");
        assertThatThrownBy(()->e.sign(header(),doc,SignedIsoEnvelope.schema(DX))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->SignedIsoEnvelope.parse("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><x>&e;</x>")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->SignedIsoEnvelope.field(doc,"Amt/@xmlns","x")).isInstanceOf(IllegalArgumentException.class);
    }
}
