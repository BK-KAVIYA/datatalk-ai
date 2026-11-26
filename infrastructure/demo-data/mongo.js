// Synthetic DataTalk AI demo, fixture v1.
db = db.getSiblingDB("sales");
const password = process.env.DEMO_DB_READ_PASSWORD;
if (!password) throw new Error("DEMO_DB_READ_PASSWORD is required");
const sequence = (length) => Array.from({ length }, (_, index) => index + 1);
const money = (amount) => NumberDecimal(amount.toFixed(2));
const date = (year, month, day) => new Date(Date.UTC(year, month, day));
const regions = ["North", "East", "South", "West"];
const names = ["Desk Dock", "Studio Display", "Travel Stand", "Cable Kit", "Setup Session", "Care Plan"];
const prices = [125, 420, 44, 25, 150, 95];
const departments = ["Engineering", "Sales", "Operations", "Support"];
const customers = sequence(30).map((id) => ({
  _id: id,
  name: "Demo Customer " + String(id).padStart(3, "0"),
  region: regions[id % 4],
  joinedOn: date(2024, 0, id + 1),
  profile: { tier: id % 3 === 0 ? "Pro" : "Standard", tags: id % 2 ? ["retail"] : ["business", "repeat"] },
  ...(id % 3 === 0 ? {} : { marketingOptIn: id % 5 === 0 ? null : true })
}));
const products = sequence(6).map((id) => ({
  _id: id, name: names[id - 1], category: ["Hardware", "Accessories", "Services"][Math.floor((id - 1) / 2)],
  unitPrice: money(prices[id - 1])
}));
const orders = sequence(240).map((id) => {
  const productId = (id - 1) % 6 + 1;
  const customerId = (id - 1) % 25 + 1;
  const quantity = id % 5 + 1;
  return {
    _id: id, customerId,
    orderDate: date(2025, Math.floor((id - 1) / 10), 5 + (id - 1) % 10),
    status: id % 13 === 0 ? "PENDING" : "PAID",
    region: customers[customerId - 1].region,
    totalAmount: money(prices[productId - 1] * quantity),
    items: [{productId, quantity}],
    fulfillment: id % 7 === 0 ? null : {channel: id % 2 ? "Online" : "Store"}
  };
});
db.customers.insertMany(customers);
db.products.insertMany(products);
db.orders.insertMany(orders);
db.orders.createIndex({ orderDate: 1 });
db.orders.createIndex({ customerId: 1 });
db.salesTransactions.insertMany(orders.filter((item) => item.status === "PAID").map((item) => ({
  _id: item._id, orderId: item._id, orderDate: item.orderDate, region: item.region,
  amount: item.totalAmount, paymentMethod: ["CARD", "TRANSFER", "CASH"][item._id % 3]
})));
db.inventory.insertMany(sequence(6).map((id) => ({
  _id: id, productId: id, available: 42 + id * 11, warehouse: regions[id % 4]
})));
db.employees.insertMany(sequence(32).map((id) => ({
  _id: id, name: "Demo Employee " + String(id).padStart(3, "0"),
  department: departments[(id - 1) % 4], hiredOn: date(2022, 0, 1 + id * 10),
  ...(id > 4 ? { supervisorId: (id - 1) % 4 + 1 } : {})
})));
db.financialRecords.insertMany(sequence(24).map((id) => ({
  _id: id, month: date(2025, id - 1, 1), revenue: money(1000 + id * 190), costs: money(500 + id * 75)
})));
db.createUser({ user: "datatalk_reader", pwd: password, roles: [{ role: "read", db: "sales" }] });
