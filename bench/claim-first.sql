-- Claim the lowest-numbered available ticket, then put it back.
begin;
select id as ticket from tickets
where drop_id = '00000000-0000-0000-0000-000000000001' and status = 'available'
order by number limit 1 for update skip locked \gset
update tickets set status = 'held', hold_id = '00000000-0000-0000-0000-000000000002' where id = :ticket;
commit;
update tickets set status = 'available', hold_id = null where id = :ticket;
