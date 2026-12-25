package com.game.match.global;

import com.game.common.deadline.Deadline;
import com.game.match.ticket.TicketHealing;
import java.util.Objects;

/** 票据判定只认 SQL：打完并已入账的票当场放掉；在排、已成局、还在打的都算在途。 */
public final class SqlTicketHealing implements TicketHealing {

    private final GlobalMatchStore store;

    public SqlTicketHealing(GlobalMatchStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override
    public Verdict healOrBlock(long playerId, Deadline d) {
        if (d.expired()) {
            throw new Deadline.DependencyException("no budget left to read the match ticket");
        }
        var row = store.ticket(playerId);
        if (row.getState() == 3 && store.releaseFinished(row, d)) {
            row = store.ticket(playerId);
        }
        return row.getState() < 1 || row.getState() > 3 ? new Free() : new InFlight(row.getTicket());
    }
}
