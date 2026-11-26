-- Synthetic DataTalk AI demo, fixture v1.
CREATE TABLE categories (
  id INT PRIMARY KEY,
  name VARCHAR(60) NOT NULL
);
CREATE TABLE customers (
  id INT PRIMARY KEY,
  name VARCHAR(80) NOT NULL,
  region VARCHAR(30) NOT NULL,
  joined_on DATE NOT NULL
);
CREATE TABLE products (
  id INT PRIMARY KEY,
  name VARCHAR(80) NOT NULL,
  category_id INT NOT NULL,
  unit_price DECIMAL(12,2) NOT NULL,
  FOREIGN KEY (category_id) REFERENCES categories(id)
);
CREATE TABLE orders (
  id INT PRIMARY KEY,
  customer_id INT NOT NULL,
  order_date DATE NOT NULL,
  status VARCHAR(30) NOT NULL,
  region VARCHAR(30) NOT NULL,
  total_amount DECIMAL(12,2) NOT NULL,
  FOREIGN KEY (customer_id) REFERENCES customers(id),
  INDEX orders_date (order_date)
);
CREATE TABLE order_items (
  id INT PRIMARY KEY,
  order_id INT NOT NULL,
  product_id INT NOT NULL,
  quantity INT NOT NULL,
  revenue DECIMAL(12,2) NOT NULL,
  FOREIGN KEY (order_id) REFERENCES orders(id),
  FOREIGN KEY (product_id) REFERENCES products(id)
);
CREATE TABLE payments (
  id INT PRIMARY KEY,
  order_id INT NOT NULL,
  payment_date DATE NOT NULL,
  method VARCHAR(30) NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  FOREIGN KEY (order_id) REFERENCES orders(id)
);
CREATE TABLE departments (
  id INT PRIMARY KEY,
  name VARCHAR(60) NOT NULL
);
CREATE TABLE employees (
  id INT PRIMARY KEY,
  name VARCHAR(80) NOT NULL,
  department_id INT NOT NULL,
  hired_on DATE NOT NULL,
  supervisor_id INT,
  FOREIGN KEY (department_id) REFERENCES departments(id)
);

INSERT INTO categories VALUES (1,'Hardware'),(2,'Accessories'),(3,'Services');
INSERT INTO products VALUES
  (1,'Desk Dock',1,125.00),(2,'Studio Display',1,420.00),(3,'Travel Stand',2,44.00),
  (4,'Cable Kit',2,25.00),(5,'Setup Session',3,150.00),(6,'Care Plan',3,95.00);
INSERT INTO departments VALUES (1,'Engineering'),(2,'Sales'),(3,'Operations'),(4,'Support');

INSERT INTO customers
WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 30)
SELECT n, CONCAT('Demo Customer ', LPAD(n, 3, '0')), ELT(MOD(n,4)+1,'North','East','South','West'),
       DATE_ADD('2024-01-01', INTERVAL n DAY)
FROM ids;

INSERT INTO orders
WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 240)
SELECT n, MOD(n - 1, 25) + 1, DATE_ADD('2025-01-05', INTERVAL FLOOR((n - 1) / 10) MONTH) + INTERVAL MOD(n - 1,10) DAY,
       IF(MOD(n, 13)=0, 'PENDING', 'PAID'), c.region, p.unit_price * (MOD(n, 5) + 1)
FROM ids JOIN products p ON p.id=MOD(n-1,6)+1 JOIN customers c ON c.id=MOD(n-1,25)+1;

INSERT INTO order_items
SELECT id, id, MOD(id - 1, 6) + 1, MOD(id, 5) + 1, total_amount FROM orders;

INSERT INTO payments
SELECT id, id, order_date, ELT(MOD(id,3)+1,'CARD','TRANSFER','CASH'), total_amount
FROM orders WHERE status='PAID';

INSERT INTO employees
WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 32)
SELECT n, CONCAT('Demo Employee ', LPAD(n, 3, '0')), MOD(n - 1, 4) + 1,
       DATE_ADD('2022-01-01', INTERVAL n * 10 DAY), IF(n > 4, MOD(n - 1, 4) + 1, NULL)
FROM ids;
