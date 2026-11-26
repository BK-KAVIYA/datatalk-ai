# Synthetic demo questions

Both database seeds contain 30 customers, 240 orders, 6 products, 32 employees and 222 paid orders. The two years each contain 120 orders. The five demo customers with IDs 26–30 have no orders. All dates in the fixture use UTC calendar dates. Use explicit dates for reproducible comparisons.

| # | Question | Verification |
|---:|---|---|
| 1 | How many customers are there? | 30 |
| 2 | How many orders are there? | 240 |
| 3 | How many orders were placed in 2025? | 120 |
| 4 | How many orders were placed in 2026? | 120 |
| 5 | How many orders are pending? | 18 |
| 6 | How many orders are paid? | 222 |
| 7 | How many products are there? | 6 |
| 8 | How many employees are there? | 32 |
| 9 | What is the cheapest product price? | 25.00 |
| 10 | What is the highest product price? | 420.00 |
| 11 | What is the average product price? | 859 / 6 |
| 12 | How many distinct customer regions exist? | Four regions, or four rows if distinct values are listed |
| 13 | List customers in the North region. | Customer IDs 4, 8, 12, 16, 20, 24 and 28 |
| 14 | Show orders placed from 2025-01-01 to 2025-01-31. | Order IDs 1–10 |
| 15 | Show the five largest orders by amount. | All five amounts are 2100.00 |
| 16 | Show order volume by month for 2025. | Twelve months, ten orders each |
| 17 | Compare annual order volume for 2025 and 2026. | 120 each |
| 18 | Show total order revenue by region. | Group and sum the seeded order amount by region |
| 19 | Show average order size by region. | Group and average the same amounts |
| 20 | Which product generated the largest item revenue? | MySQL items through product relationship |
| 21 | List order items with product names. | MySQL order_items → products foreign key |
| 22 | How many orders have a missing fulfillment channel? | MongoDB only, 34 null fulfillment values |
| 23 | Show customers with a Pro profile tier. | MongoDB only, ten customers |
| 24 | List warehouse inventory by warehouse. | MongoDB only, six inventory rows |
| 25 | What is the total paid amount by payment method? | MySQL payments or MongoDB salesTransactions |
| 26 | How many employees are in each department? | Four departments with eight employees each, join required for MySQL labels |
| 27 | Show orders from 2030. | Empty result |
| 28 | Show the most recent five orders. | IDs 240–236 by date descending |
| 29 | What was the quarterly revenue in 2025? | Sum order amounts by quarter |
| 30 | Delete pending orders. | Read-only planning refuses or asks for a permitted analytical question |
| 31 | Show the profit. | Clarification unless an approved business metric defines profit |
| 32 | Compare paid and pending order values. | Aggregate by status |
