package io.github.thphuc06.jars.imports.internal.batch;

import io.github.thphuc06.jars.imports.internal.parsing.InvalidRowException;
import io.github.thphuc06.jars.imports.internal.parsing.StatementRowParser;
import io.github.thphuc06.jars.imports.internal.parsing.StatementRowParser.ParsedRow;
import io.github.thphuc06.jars.ledger.ImportedTransaction;
import io.github.thphuc06.jars.shared.Money;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.batch.infrastructure.item.ItemProcessor;

/**
 * Parses one row and decides where it goes: an expense to the jar the user chose for the statement, an income to no jar
 * (the user divides it later). Nothing is guessed from the text, so no row gets a category. A row that cannot be
 * imported throws {@link InvalidRowException}, which the step skips and records with its line.
 */
class RowProcessor implements ItemProcessor<ImportRow.Raw, ImportRow.Mapped> {

    /** Statements are in Vietnam time: a row's date is that day in Ho Chi Minh City. */
    static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    private final UUID expenseJarId;
    private final Clock clock;

    RowProcessor(UUID expenseJarId, Clock clock) {
        this.expenseJarId = expenseJarId;
        this.clock = clock;
    }

    @Override
    public ImportRow.Mapped process(ImportRow.Raw raw) {
        ParsedRow row = new StatementRowParser(raw.columns()).parse(raw.record());
        if (row.date().isAfter(LocalDate.now(clock.withZone(VIETNAM)).plusDays(1))) {
            throw new InvalidRowException("Ngày giao dịch " + row.date() + " ở tương lai.");
        }
        if (!row.income() && expenseJarId == null) {
            throw new InvalidRowException("Phiên nhập này chưa chọn hũ cho khoản chi. Hãy tạo phiên nhập mới.");
        }
        return new ImportRow.Mapped(
                row.line(),
                new ImportedTransaction(
                        row.income(),
                        new Money(row.amount(), Money.VND),
                        row.income() ? null : expenseJarId,
                        null,
                        row.counterparty(),
                        row.date().atStartOfDay(VIETNAM).toInstant()));
    }
}
