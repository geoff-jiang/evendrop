-- Claim the first available ticket at or after a random number (1 to 150 of 200), then put it back.
\set start random(1, 150)
begin;
select id as ticket from tickets
where drop_id = '00000000-0000-0000-0000-000000000001' and status = 'available'
  and number >= :start
order by number limit 1 for update skip locked \gset
update tickets set status = 'held', hold_id = '00000000-0000-0000-0000-000000000002' where id = :ticket;
commit;
update tickets set status = 'available', hold_id = null where id = :ticket;
