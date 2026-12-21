# E-Commerce Domain Rules

- Always filter `orders` by `order_date` and exclude non-`PAID` rows when reporting GMV.
- When investigating GMV drops, compare `current` vs `baseline` totals by `region` or `category` and verify `payments.payment_status` for gateway failures.
- Never claim payment failures caused a drop without checking `payments` evidence for the same date range.
