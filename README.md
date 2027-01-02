# Evendrop

A ticket drop system built to back two claims with tests anyone can rerun:

1. **It never oversells**, even when thousands of people claim at the same moment.
2. **The queue is fair.** Everyone who arrives before a drop opens has the same chance.

Sign-in, the waiting room, claims and checkout work today. Live pages, numbered seats and deployment come next.
All traffic in this repository is simulated.

## Run it

You need Docker, with ports 5432, 8080, 8081 and 12111 free.

```sh
docker compose up --build --wait
```

Then open <http://localhost:8080/board.html>, create a drop and buy some tickets. A drop
that opens in 30 seconds has a waiting room: join it, and claim when it's your turn.
Two copies of the server run side by side, on ports 8080 and 8081, sharing one Postgres database. A third copy, the
worker, finishes payments.

You don't need an account anywhere: [ElasticMQ](https://github.com/softwaremill/elasticmq) stands in for Amazon SQS and a
[small fake](server/src/test/java/com/evendrop/fake/FakeStripe.java) stands in for Stripe. To use Stripe's own sandbox,
copy `.env.example` to `.env`, fill it in and start again.

The draw reads one public random number from [drand](https://drand.love). To work offline, run
`DRAND_URLS=http://fake-drand:12112 docker compose --profile offline up --build --wait`.

## Test it

| What | Command | Needs |
|---|---|---|
| 10,000 buyers in the waiting room | `load/waiting-room.sh` | Docker, about 8 GB of free memory |
| The same while Redis is wiped | `WIPE_REDIS=1 load/waiting-room.sh` | Docker |
| One draw, repeated from its published data | `checks/verify_draw.py DROP_ID` | Python 3 |
| 5,000 simultaneous claims on 200 tickets, 20 times | `load/rush.sh` | Docker |
| The same with a smaller crowd, 3 times | `BUYERS=1000 load/rush.sh 3` | Docker |
| 200 payments while the payment worker is killed and restarted | `load/checkout.sh` | Docker |
| Logic and race conditions | `cd server && ./mvnw test` | Docker, Java 25 |
| Ticket search comparison | `bench/run.sh` | Docker |

The load scripts sign in simulated buyers with known session tokens and lift the limit per address, because they all
come from one. Never run them against a real site.

## Results

**10,000 buyers in the waiting room, 5 runs, 2 of them with Redis wiped mid-sale:** all 200 tickets were sold in every
run, and the consistency checks found no problems. Some buyers ignored their turn or never paid, and their tickets
went to the next in line. On one shared 4-CPU machine, 95% of claims were answered within 0.5 to 1.7 seconds,
depending on the run. That is over the 0.5 second goal, which needs a test on separate machines. These runs used a
stand-in for drand, not its public servers.

**Joining earlier doesn't help:** in 1,000 draws of 10,000 entries, each tenth of the line won between 9,796 and 10,223
of the 100,000 winning places. A chi-square test gives 14.2. Chance alone would go above 21.67 in 1 of 100 such tests.


**5,000 buyers, 200 tickets, 20 runs:** exactly 200 tickets were held in every run, the other 4,800 buyers
were told there were none left, and [the consistency checks](checks/invariants.sql) found no problems.
The slowest answer took 5.5 seconds, in the first run after the servers started. The load generator, both servers and Postgres shared one
4-CPU machine, so the timings show relative behavior, not capacity.

**200 buyers paying, every event delivered three times, worker killed mid-sale, 3 runs:** all 200 tickets were sold in
every run, with exactly 200 charges and no payment charged twice. The worker was killed after 34 to 53 sales. A typical
sale then took 8 to 11 seconds to settle, because the queue waits 10 seconds before redelivering a message. This ran
against the fake Stripe. Stripe's real sandbox has not been tested yet.

**Where to start looking for a free ticket:** starting at a random ticket was 1 to 3% faster than starting at the
first one, once warmed up, with 40 connections. That is too small to matter here, so claims take the lowest number.

## How the waiting room works

1. Creating a drop fixes everything that decides the draw: a secret seed, whose fingerprint is public, and the number of
   a future [drand](https://drand.love) round. drand publishes a random number every 3 seconds that nobody can predict.
2. Until the drop opens, each account can join once. Then entries close, and the list of entry IDs is public.
3. At least 5 seconds later, the named round comes out. The seed and its number make a key, and each entry's place comes
   from `HMAC-SHA256(key, entry ID)`. Whoever joins after the opening queues behind, in order of arrival.
4. People get a turn only while there are tickets for them. Each open turn sets two tickets aside for 2 minutes. After a
   missed turn, the next person is up, and the one who missed it can join again at the back.
5. Once the organizer reveals the seed, anyone can repeat the draw.

The queue itself is in Postgres. Redis has a copy that answers "how many are ahead of me?" quickly, along with copies of
sessions and the rate limits. If Redis is wiped, the copy is rebuilt within about a second. If it's down, Postgres answers.

Rate limits stop one account or address from flooding the servers. They don't stop someone with many accounts, who
gets one chance for each. The draw checker trusts drand's servers and doesn't verify drand's signatures itself.

The code is in [`EntryRepository`](server/src/main/java/com/evendrop/queue/EntryRepository.java) and
[`Draw`](server/src/main/java/com/evendrop/queue/Draw.java).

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

Signing up or in sets a session cookie, which every request except reading a drop needs.

| Request | Result |
|---|---|
| `POST /api/accounts` `{"email": "...", "password": "..."}` | Signs up |
| `POST /api/session`, `DELETE /api/session` | Signs in and out |
| `POST /api/drops` `{"name": "...", "ticketCount": 200, "opensAt": "..."}` | Creates a drop. Without `opensAt` it has no waiting room |
| `GET /api/drops/{id}` | Available, held and sold counts |
| `POST /api/drops/{id}/entry` | Joins the queue, or joins again after a missed turn |
| `GET /api/drops/{id}/entry` | Your status and position |
| `GET /api/drops/{id}/draw` | The data needed to repeat the draw |
| `POST /api/drops/{id}/draw/reveal` | Publishes the seed, for the organizer |
| `POST /api/drops/{id}/holds` `{"quantity": 2}` | `201` with ticket numbers and a deadline, `403` if it isn't your turn, `409` if there aren't enough or you'd pass two in total, `503` if it's worth retrying |
| `GET /api/holds/{id}` | One of your holds |
| `DELETE /api/holds/{id}` | Gives the tickets back early, `409` if the hold has ended or is being paid |
| `POST /api/holds/{id}/payment` | Starts the payment and returns its `intentId` and `clientSecret`, `409` if the hold has ended |
| `POST /api/stripe/events` | Receives events from Stripe |
