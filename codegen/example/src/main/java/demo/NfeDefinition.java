package demo;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlMapping;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Defines the Brazilian electronic invoice (NF-e) projection used to compare
 * generated lookups with ordinary mapping lookups. Both variants read the
 * same paths and produce the same record types.
 */
public final class NfeDefinition {
    private NfeDefinition() {
    }

    /**
     * Invoice identification from {@code infNFe/ide}.
     *
     * @param number   invoice number from {@code nNF}
     * @param issuedAt issue time from {@code dhEmi}, converted to an instant
     */
    public record Ide(Long number, Instant issuedAt) {
    }

    /**
     * Issuer or recipient selected from the invoice.
     *
     * @param taxId issuer CNPJ or the recipient's first non-blank CPF, CNPJ or foreign identifier
     * @param name  registered name from {@code xNome}
     * @param uf    state abbreviation from the corresponding address
     */
    public record Party(String taxId, String name, String uf) {
    }

    /**
     * One product line from a {@code det} group.
     *
     * @param number      line number from the {@code nItem} attribute
     * @param code        product code from {@code cProd}
     * @param description product description from {@code xProd}
     * @param amount      line amount from {@code vProd}
     */
    public record Item(Integer number, String code, String description, BigDecimal amount) {
    }

    /**
     * Processing status from {@code protNFe/infProt}.
     *
     * @param accessKey invoice access key from {@code chNFe}
     * @param status    response code from {@code cStat}
     * @param reason    response message from {@code xMotivo}
     */
    public record Protocol(String accessKey, Integer status, String reason) {
    }

    /**
     * Selected data from one processed invoice.
     *
     * @param id          literal {@code Id} attribute of {@code infNFe}
     * @param ide         invoice number and issue time
     * @param emit        issuer
     * @param dest        recipient
     * @param items       product lines in document order, empty when no group matched
     * @param totalAmount reported invoice total from {@code vNF}
     * @param protocol    processing response
     */
    public record Nfe(String id, Ide ide, Party emit, Party dest, List<Item> items,
                      BigDecimal totalAmount, Protocol protocol) {
    }

    /** Collects invoice fields and committed product lines for a single document. */
    private static final class Draft {
        String id, emitTax, emitName, emitUf, destTax, destName, destUf, accessKey, reason;
        Long number;
        Instant issuedAt;
        BigDecimal total;
        Integer status;
        final List<Item> items = new ArrayList<>();

        Nfe finish() {
            return new Nfe(
                    id, new Ide(number, issuedAt), new Party(emitTax, emitName, emitUf),
                    new Party(destTax, destName, destUf), items, total,
                    new Protocol(accessKey, status, reason)
            );
        }
    }

    /** Accumulates one product line until its enclosing {@code det} element closes. */
    private static final class ItemDraft {
        Integer number;
        String code, description;
        BigDecimal amount;
    }

    /**
     * Builds the definition shared by the generator and the invoice benchmarks.
     * Each {@code det} occurrence appends an item. Missing scalar values remain
     * {@code null}, even inside the identification, party and protocol records.
     *
     * @return a reusable mapping rooted at {@code /nfeProc}
     */
    public static XmlMapping<Nfe> mapping() {
        return Xml.mapping(Draft::new)
                .attr("/nfeProc/NFe/infNFe@Id", (d, v) -> d.id = v.asString())
                .text("/nfeProc/NFe/infNFe/ide/nNF", (d, v) -> d.number = v.asLong())
                .text("/nfeProc/NFe/infNFe/ide/dhEmi", (d, v) -> d.issuedAt = v.asInstant())
                .text("/nfeProc/NFe/infNFe/emit/CNPJ", (d, v) -> d.emitTax = v.asString())
                .text("/nfeProc/NFe/infNFe/emit/xNome", (d, v) -> d.emitName = v.asString())
                .text("/nfeProc/NFe/infNFe/emit/enderEmit/UF", (d, v) -> d.emitUf = v.asString())
                .firstOf(
                        (d, v) -> d.destTax = v.asString(), "/nfeProc/NFe/infNFe/dest/CPF",
                        "/nfeProc/NFe/infNFe/dest/CNPJ", "/nfeProc/NFe/infNFe/dest/idEstrangeiro"
                )
                .text("/nfeProc/NFe/infNFe/dest/xNome", (d, v) -> d.destName = v.asString())
                .text("/nfeProc/NFe/infNFe/dest/enderDest/UF", (d, v) -> d.destUf = v.asString())
                .group(
                        "/nfeProc/NFe/infNFe/det", ItemDraft::new,
                        (d, i) -> d.items.add(new Item(i.number, i.code, i.description, i.amount))
                )
                .attr("@nItem", (i, v) -> i.number = v.asInt())
                .text("prod/cProd", (i, v) -> i.code = v.asString())
                .text("prod/xProd", (i, v) -> i.description = v.asString())
                .text("prod/vProd", (i, v) -> i.amount = v.asDecimal())
                .endGroup()
                .text("/nfeProc/NFe/infNFe/total/ICMSTot/vNF", (d, v) -> d.total = v.asDecimal())
                .text("/nfeProc/protNFe/infProt/chNFe", (d, v) -> d.accessKey = v.asString())
                .text("/nfeProc/protNFe/infProt/cStat", (d, v) -> d.status = v.asInt())
                .text("/nfeProc/protNFe/infProt/xMotivo", (d, v) -> d.reason = v.asString())
                .build(Draft::finish);
    }
}
