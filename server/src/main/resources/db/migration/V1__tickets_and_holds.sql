create table drops (
    id           uuid primary key,
    name         text not null,
    ticket_count integer not null check (ticket_count > 0),
    created_at   timestamptz not null default now()
);

create table holds (
    id         uuid primary key,
    drop_id    uuid not null references drops,
    account_id uuid not null,
    quantity   integer not null check (quantity between 1 and 2),
    status     text not null check (status in ('active', 'expired', 'confirmed')),
    created_at timestamptz not null default now(),
    expires_at timestamptz not null
);

-- The expiry job looks for active holds whose time is up.
create index holds_due on holds (expires_at) where status = 'active';
create index holds_by_account on holds (drop_id, account_id);

-- One row per ticket. Selling more than ticket_count would need a row that does not exist.
create table tickets (
    id      bigint generated always as identity primary key,
    drop_id uuid not null references drops,
    number  integer not null,
    status  text not null default 'available' check (status in ('available', 'held', 'sold')),
    hold_id uuid references holds,
    unique (drop_id, number),
    check ((status = 'available') = (hold_id is null))
);

-- Holds only available tickets, so sold ones never slow down a claim.
create index tickets_available on tickets (drop_id, number) where status = 'available';
create index tickets_by_hold on tickets (hold_id) where hold_id is not null;
