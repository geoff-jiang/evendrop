# Evendrop

A ticket drop system built to back two claims with tests anyone can rerun:

1. **It never oversells**, even when thousands of people claim at the same moment.
2. **The queue is fair.** Everyone who arrives before a drop opens has the same chance.

Claims, holds and checkout work today. The waiting room and deployment come next.
All traffic in this repository is simulated.

## Run it

You need Docker, with ports 5432, 8080, 8081 and 12111 free.

```sh
docker compose up --build --wait
```

Then open <http://localhost:8080/board.html>, create a drop, claim some tickets and pay for them.
Two copies of the server run side by side, on ports 8080 and 8081, sharing one Postgres database. A third copy, the
worker, finishes payments.

No accounts are needed: [ElasticMQ](https://github.com/softwaremill/elasticmq) stands in for Amazon SQS and a
[small fake](server/src/test/java/com/evendrop/fake/FakeStripe.java) stands in for Stripe. To use Stripe's own sandbox,
copy `.env.example` to `.env`, fill it in and start again.

## Test it

| What | Command | Needs |
|---|---|---|
| 5,000 simultaneous claims on 200 tickets, 20 times | `load/rush.sh` | Docker |
| The same with a smaller crowd, 3 times | `BUYERS=1000 load/rush.sh 3` | Docker |
| 200 payments while the payment worker is killed and restarted | `load/checkout.sh` | Docker |
| Logic and race conditions | `cd server && ./mvnw test` | Docker, Java 25 |
| Ticket search comparison | `bench/run.sh` | Docker |

## Results

**5,000 buyers, 200 tickets, 20 runs:** exactly 200 tickets were held in every run, the other 4,800 buyers
were told there were none left, and [the consistency checks](checks/invariants.sql) found no problems.
The slowest answer took 4.1 seconds, in the first run after the servers started. The load generator, both servers and Postgres shared one
4-CPU machine, so the timings show relative behavior, not capacity.

**200 buyers paying, every event delivered three times, worker killed mid-sale, 5 runs:** all 200 tickets were sold in
every run, with exactly 200 charges and no payment charged twice. The worker was killed after 20 to 49 sales. A typical
sale then took 6 to 8 seconds to settle, because the queue waits 10 seconds before redelivering a message. This ran
against the fake Stripe. Stripe's real sandbox has not been tested yet.

**Where to start looking for a free ticket:** starting at a random ticket was 1 to 3% faster than starting at the
first one, once warmed up, with 40 connections. That is too small to matter here, so claims take the lowest number.

## How a claim works

Every ticket is a row in Postgres. A claim runs one transaction that:

1. takes a lock for this account and drop, and refuses if the account would end up with more than two tickets;
2. finds free tickets and locks them, stepping over any that another claim has locked (`FOR UPDATE SKIP LOCKED`);
3. creates a hold with a deadline five minutes away;
4. marks the tickets as held.

If it can't get every ticket it asked for, it changes nothing. A job on each server puts tickets from overdue holds
back on sale every second. Paying and expiring update the same hold row, so only one of them can win.

The code is in [`HoldRepository`](server/src/main/java/com/evendrop/hold/HoldRepository.java).

## How a payment works

1. The server creates a Stripe payment that reserves the money without taking it. The buyer approves it with Stripe.
2. Stripe sends an event. The server checks its signature, puts it on the queue and only then answers.
3. The worker moves the hold from `active` to `capturing`, which works only if its time isn't up. From then on the hold can't expire.
4. The worker takes the money and marks the tickets as sold.

If the hold ran out first, the worker releases the reserved money instead. Events can arrive twice, late or out of
order, so the worker acts on the current status of the hold and not on what the event says. If it dies halfway, the queue
delivers the message again, and Stripe takes the money for a payment only once.

The code is in [`PaymentProcessor`](server/src/main/java/com/evendrop/payment/PaymentProcessor.java).

## API

Send an `X-Account-Id` header with any UUID. It stands in for sign-in for now.

| Request | Result |
|---|---|
| `POST /api/drops` `{"name": "...", "ticketCount": 200}` | Creates a drop |
| `GET /api/drops/{id}` | Available, held and sold counts |
| `POST /api/drops/{id}/holds` `{"quantity": 2}` | `201` with ticket numbers and a deadline, `409` if there aren't enough or you'd pass two in total, `503` if it's worth retrying |
| `GET /api/holds/{id}` | One of your holds |
| `DELETE /api/holds/{id}` | Gives the tickets back early, `409` if the hold has ended or is being paid |
| `POST /api/holds/{id}/payment` | Starts the payment and returns its `intentId` and `clientSecret`, `409` if the hold has ended |
| `POST /api/stripe/events` | Receives events from Stripe |
