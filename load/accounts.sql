-- 10,000 signed-in buyers for load tests, with session tokens the scripts can guess. Never run this on a real site.
insert into accounts (id, email, password_hash)
select ('00000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid, 'buyer' || n || '@load.test', '!'
from generate_series(1, 10000) n
on conflict do nothing;

insert into sessions (token_hash, account_id, expires_at)
select sha256(('load-test-' || n)::bytea), ('00000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid, now() + interval '1 day'
from generate_series(1, 10000) n
on conflict (token_hash) do update set expires_at = excluded.expires_at;
