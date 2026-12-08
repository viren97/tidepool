-- Sample data for `data: seed` (loaded with psql after the migrations).
INSERT INTO orders (item, amount, status) VALUES
    ('Blue mug', 12.50, 'PAID'),
    ('Notebook', 4.20, 'PAID'),
    ('Desk lamp', 31.00, 'CREATED');
