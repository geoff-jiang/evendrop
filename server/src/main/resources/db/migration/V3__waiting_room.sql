create table accounts (
    id            uuid primary key,
    email         text not null,
    password_hash text not null,
    created_at    timestamptz not null default now()
);
create unique index accounts_email on accounts (lower(email));

-- Only a hash of each session token is stored, so a leaked table can't be used to sign in.
create table sessions (
    token_hash bytea primary key,
    account_id uuid not null references accounts,
    expires_at timestamptz not null
);

-- A drop with an opening time has a waiting room. Without one, anyone can claim at once.
alter table drops
    add column organizer_id     uuid references accounts,
    add column opens_at         timestamptz,
    add column seed             bytea,
    add column seed_hash        text,
    add column drand_round      bigint,
    add column drand_randomness text,
    add column drawn_at         timestamptz,
    add column seed_revealed_at timestamptz,
    add column sold_out_at      timestamptz,
    add check ((opens_at is null) = (seed is null)
           and (opens_at is null) = (seed_hash is null)
           and (opens_at is null) = (drand_round is null)),
    add check ((drawn_at is null) = (drand_randomness is null));

-- Late arrivals take the next number. The draw gives out 1, 2, 3, ..., so it always comes first.
create sequence late_places start 1000000000;

-- One row per account and drop, which is what "one entry each" means.
create table entries (
    id           uuid primary key,
    drop_id      uuid not null references drops,
    account_id   uuid not null references accounts,
    early        boolean not null,
    joined_at    timestamptz not null default clock_timestamp(),
    draw_place   integer, -- the result of the draw, never changed afterwards
    place        bigint,  -- where the entry stands now; changes if it rejoins
    status       text not null default 'waiting'
                 check (status in ('waiting', 'open', 'missed', 'claimed', 'sold_out')),
    reserved     integer not null default 0 check (reserved between 0 and 2),
    turn_ends_at timestamptz,
    unique (drop_id, account_id),
    unique (drop_id, draw_place),
    check ((status = 'open') = (reserved > 0)),
    check (status <> 'open' or turn_ends_at is not null)
);
create index entries_waiting on entries (drop_id, place) where status = 'waiting';
create index entries_open on entries (drop_id) where status = 'open';
