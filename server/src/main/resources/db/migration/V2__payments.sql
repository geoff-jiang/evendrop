alter table drops add column price_cents integer not null default 2500 check (price_cents >= 50);

alter table holds drop constraint holds_status_check;
update holds set status = 'paid' where status = 'confirmed';
alter table holds
    add constraint holds_status_check check (status in ('active', 'capturing', 'paid', 'expired', 'failed')),
    add column payment_intent_id text unique,
    add column capturing_since timestamptz;

-- The recovery job looks for captures that never finished.
create index holds_capturing on holds (capturing_since) where status = 'capturing';
