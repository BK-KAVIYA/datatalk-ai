db = db.getSiblingDB("datatalk");
const password = process.env.APP_MONGO_PASSWORD;
if (!password) throw new Error("APP_MONGO_PASSWORD is required");
db.createUser({
  user: "datatalk",
  pwd: password,
  roles: [{ role: "readWrite", db: "datatalk" }]
});
