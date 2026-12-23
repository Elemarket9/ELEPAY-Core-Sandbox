package com.elepay.rails.iso20022;

import com.elepay.common.ApiException;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import java.util.HashSet;

/**
 * Reads ISO 20022 pain.001 (customer credit transfer initiation) files from payroll and ERP systems into
 * payout instructions (interoperability gap P-2).
 *
 * <p>Safe by construction: DTDs and external entities are refused (no XXE), files are size-capped, amounts
 * must be exact to the pesewa, and declared control totals must match the transactions.
 *
 * <p>Destination conventions:
 * <ul>
 *   <li>Bank account: {@code CdtrAcct/Id/Othr/Id} (or {@code IBAN}); receiving bank in
 *       {@code CdtrAgt/FinInstnId/ClrSysMmbId/MmbId} (bank code) or {@code BICFI}.</li>
 *   <li>Mobile money wallet: {@code CdtrAcct/Id/Othr/SchmeNm/Prtry} = {@code MSISDN} (or {@code MOMO}), the
 *       phone number in {@code Othr/Id}, and the network code
 *       in {@code CdtrAgt/FinInstnId/ClrSysMmbId/MmbId}.</li>
 * </ul>
 */
public final class Pain001Reader {
    public static final int MAX_BYTES = 2 * 1024 * 1024;

    public record Instruction(String endToEndId, long amountPesewas, String type, String network,
                              String accountNumber, String accountName, String remittance, String debtorName, String debtorAccount) {}

    public record File(String messageId, List<Instruction> instructions) {}

    private Pain001Reader() {}

    public static File read(String xml) {
        return read(xml, "GHS");
    }

    public static File read(String xml, String expectedCurrency) {
        String currency = (expectedCurrency == null || expectedCurrency.isBlank()) ? "GHS" : expectedCurrency.strip().toUpperCase(java.util.Locale.ROOT);
        if (xml == null || xml.isBlank()) throw invalid("The pain.001 file is empty");
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw invalid("The pain.001 file is larger than 2 MB; split it into batches");
        Document doc = parse(bytes);
        Element root = doc.getDocumentElement();
        String ns = root.getNamespaceURI();
        if (!"Document".equals(root.getLocalName()) || ns == null || !ns.matches("urn:iso:std:iso:20022:tech:xsd:pain\\.001\\.001\\.[0-9]{2}")) {
            throw invalid("Not an ISO 20022 pain.001 document");
        }
        Element body = first(root, "CstmrCdtTrfInitn");
        Element header = first(body, "GrpHdr");
        String messageId = text(header, "MsgId");
        if (messageId == null || messageId.isBlank() || messageId.length() > 64) throw invalid("Invalid MsgId");
        var references = new HashSet<String>();
        List<Instruction> out = new ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (Element payment : all(body, "PmtInf")) for (Element tx : all(payment, "CdtTrfTxInf")) {
            Instruction i = instruction(tx, payment, currency);
            if (!references.add(i.endToEndId())) throw invalid("Duplicate EndToEndId");
            out.add(i);
            sum = sum.add(BigDecimal.valueOf(i.amountPesewas(), 2));
        }
        if (out.isEmpty()) throw invalid("The pain.001 file has no credit transfers");
        String declaredCount = text(header, "NbOfTxs");
        if (declaredCount != null && !declaredCount.equals(String.valueOf(out.size()))) {
            throw invalid("NbOfTxs is " + declaredCount + " but the file has " + out.size() + " transfers");
        }
        String declaredSum = text(header, "CtrlSum");
        if (declaredSum != null) {
            try {
                if (!declaredSum.matches("[0-9]{1,30}(\\.[0-9]{1,2})?") || new BigDecimal(declaredSum).compareTo(sum) != 0)
                    throw invalid("CtrlSum does not match the transfers");
            } catch (NumberFormatException e) { throw invalid("Invalid CtrlSum"); }
        }
        return new File(messageId, List.copyOf(out));
    }

    private static Instruction instruction(Element tx, Element payment, String expectedCurrency) {
        String e2e = text(first(tx, "PmtId"), "EndToEndId");
        if (e2e == null || e2e.isBlank() || "NOTPROVIDED".equalsIgnoreCase(e2e)) {
            throw invalid("Every transfer needs a unique EndToEndId (it becomes the payout reference)");
        }
        if (e2e.length() > 64) throw invalid("EndToEndId " + e2e + " is longer than 64 characters");
        Element amt = first(first(tx, "Amt"), "InstdAmt");
        if (amt == null) throw invalid("Transfer " + e2e + " has no InstdAmt");
        if (!expectedCurrency.equals(amt.getAttribute("Ccy"))) {
            throw invalid("Transfer " + e2e + " is in " + amt.getAttribute("Ccy") + "; only " + expectedCurrency + " is supported");
        }
        long pesewas;
        try {
            String value = simpleText(amt);
            if (!value.matches("[0-9]{1,19}(\\.[0-9]{1,2})?")) throw new NumberFormatException();
            pesewas = new BigDecimal(value).movePointRight(2).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalid("Transfer " + e2e + " amount must be a " + expectedCurrency + " amount with at most 2 decimals");
        }
        if (pesewas <= 0) throw invalid("Transfer " + e2e + " amount must be positive");

        String name = text(first(tx, "Cdtr"), "Nm");
        if (name == null || name.isBlank()) throw invalid("Transfer " + e2e + " has no creditor name (Cdtr/Nm)");
        Element acctId = first(first(tx, "CdtrAcct"), "Id");
        if (acctId == null) throw invalid("Transfer " + e2e + " has no creditor account (CdtrAcct/Id)");
        String iban = text(acctId, "IBAN");
        Element othr = first(acctId, "Othr");
        if (iban != null && othr != null) throw invalid("Ambiguous creditor account");
        String account = iban != null ? iban : text(othr, "Id");
        if (account == null || account.isBlank()) throw invalid("Transfer " + e2e + " has no creditor account number");
        String scheme = text(first(othr, "SchmeNm"), "Prtry");

        Element agent = first(first(tx, "CdtrAgt"), "FinInstnId");
        String member = text(first(agent, "ClrSysMmbId"), "MmbId");
        String bic = text(agent, "BICFI");
        boolean wallet = scheme != null && Set.WALLET.contains(scheme.trim().toUpperCase(Locale.ROOT));
        String network = member != null && !member.isBlank() ? member.trim() : bic;
        if (network == null || network.isBlank()) {
            throw invalid("Transfer " + e2e + " needs the receiving " + (wallet ? "network" : "bank")
                    + " in CdtrAgt/FinInstnId/ClrSysMmbId/MmbId");
        }
        if (wallet) network = network.toLowerCase(Locale.ROOT);
        String remittance = text(first(tx, "RmtInf"), "Ustrd");
        return new Instruction(e2e.trim(), pesewas, wallet ? "momo" : "bank", network, account.trim(),
                name.trim(), remittance, text(first(payment, "Dbtr"), "Nm"),
                text(first(first(first(payment, "DbtrAcct"), "Id"), "Othr"), "Id"));
    }

    private static final class Set {
        static final java.util.Set<String> WALLET = java.util.Set.of("MSISDN", "MOMO", "MOBILE_MONEY");
    }

    private static Document parse(byte[] bytes) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            return b.parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            throw invalid("The pain.001 file is not well-formed XML");
        }
    }

    private static Element first(Element parent, String local) {
        var nodes = all(parent, local);
        if (nodes.size() > 1) throw invalid("Duplicate " + local);
        return nodes.isEmpty() ? null : nodes.getFirst();
    }
    private static List<Element> all(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        if (parent == null) return out;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element e && local.equals(e.getLocalName())) {
                if (!parent.getNamespaceURI().equals(e.getNamespaceURI())) throw invalid("Unexpected element namespace");
                out.add(e);
            }
        }
        return out;
    }
    private static String text(Element parent, String local) {
        Element e = first(parent, local);
        return e == null ? null : simpleText(e);
    }
    private static String simpleText(Element element) {
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element) throw invalid("Unexpected nested element");
        return element.getTextContent().trim();
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("invalid_pain001", message);
    }
}
