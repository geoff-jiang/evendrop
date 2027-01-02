-- Lists every broken rule. No rows means the data is consistent.
select 'ticket count differs from the drop' as problem, d.id::text as id
from drops d left join tickets t on t.drop_id = d.id
group by d.id having count(t.id) <> d.ticket_count

union all
select 'ticket status does not match its hold', t.id::text
from tickets t join holds h on h.id = t.hold_id
where (t.status, h.status) not in (('held', 'active'), ('held', 'capturing'), ('sold', 'paid'))

union all
select 'ticket belongs to a hold from another drop', t.id::text
from tickets t join holds h on h.id = t.hold_id
where t.drop_id <> h.drop_id

union all
select 'hold does not have the tickets it promised', h.id::text
from holds h left join tickets t on t.hold_id = h.id
group by h.id, h.status, h.quantity
having count(t.id) <> case when h.status in ('expired', 'failed') then 0 else h.quantity end

union all
select 'account has more than two tickets in a drop', account_id::text
from holds where status not in ('expired', 'failed')
group by drop_id, account_id having sum(quantity) > 2;
