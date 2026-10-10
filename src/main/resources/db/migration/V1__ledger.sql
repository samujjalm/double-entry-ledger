-- General ledger (GL) accounts: the level the balance sheet is drawn at.
create table general_ledger (
    id         uuid primary key,
    code       text        not null unique,
    name       text        not null,
    type       text        not null check (type in ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    currency   char(3)     not null,
    created_at timestamptz not null default clock_timestamp()
);

-- Sub-ledgers: many per GL account, each with its own balance, summing back to the GL.
create table sub_ledger (
    id                uuid primary key,
    general_ledger_id uuid        not null references general_ledger (id),
    code              text        not null unique,
    name              text        not null,
    created_at        timestamptz not null default clock_timestamp()
);
create index sub_ledger_gl_idx on sub_ledger (general_ledger_id);

-- Settlement machinery (declared before posting_line, which references it).
create table settlement_configuration (
    id                             uuid primary key,
    name                           text        not null unique,
    currency                       char(3)     not null,
    aggregation_type               text        not null check (aggregation_type in ('NETTED', 'GROSS_BUY', 'GROSS_SELL')),
    partner_suspense_sub_ledger_ids uuid[]     not null check (cardinality(partner_suspense_sub_ledger_ids) > 0),
    business_processes             text[]      not null default '{}',
    client_sub_ledger_id           uuid        not null references sub_ledger (id),
    transit_sub_ledger_id          uuid        not null references sub_ledger (id),
    created_at                     timestamptz not null default clock_timestamp()
);

-- Sub-cent remainder carried from one run to the next, per configuration.
create table carryover (
    configuration_id uuid primary key references settlement_configuration (id),
    amount           numeric(20, 6) not null default 0 check (amount > -0.01 and amount < 0.01)
);

create table ledger_settlement (
    id                uuid primary key,
    idempotency_key   text           not null unique,
    configuration_id  uuid           not null references settlement_configuration (id),
    state             text           not null check (state in ('EXECUTING', 'COMPLETED', 'ERROR')),
    window_from       timestamptz    not null,
    window_to         timestamptz    not null,
    net_amount        numeric(20, 6),
    carryover_in      numeric(20, 6),
    settlement_amount numeric(20, 6),
    carryover_out     numeric(20, 6),
    money_movement    text,
    lines_settled     int,
    error             text,
    created_at        timestamptz    not null default clock_timestamp(),
    completed_at      timestamptz
);

-- A posting (journal entry): the atomic, immutable unit of the ledger.
create table posting (
    id                         uuid primary key,
    idempotency_key            text        not null unique,
    description                text        not null,
    business_process           text,
    currency                   char(3)     not null,
    reverses_posting_id        uuid unique references posting (id),
    produced_by_settlement_id  uuid references ledger_settlement (id),
    created_at                 timestamptz not null default clock_timestamp()
);

-- Posting lines: account + side + strictly positive amount. Direction lives in `side`, never in a sign.
create table posting_line (
    id                   uuid primary key,
    posting_id           uuid           not null references posting (id),
    sub_ledger_id        uuid           not null references sub_ledger (id),
    general_ledger_id    uuid           not null references general_ledger (id),
    side                 text           not null check (side in ('DEBIT', 'CREDIT')),
    amount               numeric(20, 6) not null check (amount > 0),
    currency             char(3)        not null,
    account_ref          text,
    -- "settled" is the presence of this FK, not a status column.
    ledger_settlement_id uuid references ledger_settlement (id),
    created_at           timestamptz    not null default clock_timestamp()
);
create index posting_line_posting_idx on posting_line (posting_id);
create index posting_line_sub_ledger_idx on posting_line (sub_ledger_id, created_at);
create index posting_line_unsettled_idx on posting_line (sub_ledger_id, created_at)
    where ledger_settlement_id is null;

-- ───────────── Invariant: sum(debit) = sum(credit) per posting, enforced by the database ─────────────
create function check_posting_balanced() returns trigger as
$$
declare
    d numeric;
    c numeric;
begin
    select coalesce(sum(amount) filter (where side = 'DEBIT'), 0),
           coalesce(sum(amount) filter (where side = 'CREDIT'), 0)
    into d, c
    from posting_line
    where posting_id = new.posting_id;

    if d <> c then
        raise exception 'posting % is unbalanced: debit % <> credit %', new.posting_id, d, c
            using errcode = '23514';
    end if;
    return null;
end
$$ language plpgsql;

create constraint trigger posting_balanced
    after insert on posting_line
    deferrable initially deferred
    for each row execute function check_posting_balanced();

-- ───────────── Append-only: nothing is edited; mistakes are corrected by posting the reverse ─────────────
create function posting_immutable() returns trigger as
$$
begin
    raise exception '% is append-only (% rejected)', tg_table_name, tg_op using errcode = '55000';
end
$$ language plpgsql;

create trigger posting_no_change before update or delete on posting
    for each row execute function posting_immutable();

create function posting_line_guard() returns trigger as
$$
begin
    if tg_op = 'DELETE' then
        raise exception 'posting_line is append-only (DELETE rejected)' using errcode = '55000';
    end if;
    -- the only permitted mutation: stamping an unsettled line with its settlement, exactly once
    if old.ledger_settlement_id is not null
        or new.ledger_settlement_id is null
        or (new.id, new.posting_id, new.sub_ledger_id, new.general_ledger_id, new.side, new.amount,
            new.currency, new.account_ref, new.created_at)
           is distinct from
           (old.id, old.posting_id, old.sub_ledger_id, old.general_ledger_id, old.side, old.amount,
            old.currency, old.account_ref, old.created_at) then
        raise exception 'posting_line is append-only (only a one-time settlement stamp is allowed)'
            using errcode = '55000';
    end if;
    return new;
end
$$ language plpgsql;

create trigger posting_line_no_change before update or delete on posting_line
    for each row execute function posting_line_guard();

-- ───────────── Settlement state machine is forward-only: EXECUTING -> COMPLETED | ERROR ─────────────
create function settlement_forward_only() returns trigger as
$$
begin
    if old.state <> 'EXECUTING' then
        raise exception 'settlement % is % and can no longer change', old.id, old.state
            using errcode = '55000';
    end if;
    return new;
end
$$ language plpgsql;

create trigger settlement_state_guard before update on ledger_settlement
    for each row execute function settlement_forward_only();
