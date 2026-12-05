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

**Which values are real.** The ISIN, CUSIP and SEDOL codes have valid check digits, verified
independently of the loader, and are believed to be the instruments' real codes. The IB contract ids
for AAPL (265598), SPY (756733) and EURUSD (12087792) are as commonly published; every other
`IB_CONID` (the 3456789xx series) is **illustrative**. Vendor tickers follow each vendor's published
pattern but were not looked up one by one.
