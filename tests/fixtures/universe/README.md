# Universe samples

Sample universe files, one per layer, read by the Java suite (`InstrumentCsvTest`,
`IdentifierCsvTest`). They exist to show that every instrument type and every naming case is
represented, not as market data to trade on.

- `instruments.csv`: schema A, `Instrument` v2. One row per instrument, one column per field, named
  as the field. Covers STK (US, JP with a 100-share round lot, UK quoted in pence), ETF, IND, FUT
  (CL, OJ quoted in cents, an index future on N225), OPT (on a stock and on a future), BOND, CASH
  and CRYPTO.
- `identifiers.csv`: schema B, `InstrumentIdentifier`, in wide form. One row per instrument, one
  column per scheme (the original's "pseudonym"); each non-empty cell becomes one record. Within a
  column a value names exactly one instrument.
- `universes.csv`: schema C, `Universe` and `UniverseMember`, in long form like the original's
  index constituent files. One row per (universe, snapshot, instrument); each snapshot is complete,
  so `US_EQTY` at 2024-06-03 without SPY means SPY has left, and `TRADED` at 2024-05-15 adds the
  Treasury on its issue date. Index sets are small true subsets of the real indexes.
- `restrictions.csv`: schema D, `TradingRestriction`. One row per restriction that is not the
  default, plus the rows that lift one. Includes the overlap case: 4043 halted firm-wide while the
  EGERIA strategy is liquidating it, so it must be closed but may not trade until the halt lifts.
- `broker_mappings.csv`: schema E, `BrokerMapping`, for IB. Sparse rows at two levels: ROOT
  rows say once what every contract of a family shares (CL on NYMEX), INSTRUMENT rows what is
  particular (a contract's cutoff dates, a stock's routing). The Treasury has no IB mapping, so a
  completeness check has a gap to find; the CL root changes data stream on 2024-06-03. Cutoff dates
  are illustrative, placed before each contract's last trade date as IB's would be.
- `timeline_2024-03-01_2024-06-30.jsonl`: what the Java `UniverseGateway` publishes from the five
  files above over a run from 2024-03-01 to 2024-06-30, as tagged JSON: the opening image dated to
  the run's start (126 records), then the changes dated during the run (18). Pinned by the Java
  `UniverseTimelineFixtureTest` and replayed by the Python `test_universe_client.py`, so both
  languages' universe clients are tested on the same stream. Regenerate after an intended change
  with `mvn test -Dtest=UniverseTimelineFixtureTest -Dpulse.regenFixtures=true`.

**Which values are real.** The ISIN, CUSIP and SEDOL codes have valid check digits, verified
independently of the loader, and are believed to be the instruments' real codes. The IB contract ids
for AAPL (265598), SPY (756733) and EURUSD (12087792) are as commonly published; every other
`IB_CONID` (the 3456789xx series) is **illustrative**. Vendor tickers follow each vendor's published
pattern but were not looked up one by one.
