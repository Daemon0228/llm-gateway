import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

class SeedConsoleDemo {
    public static void main(String[] args) throws Exception {
        String url = env("M7_DEMO_DB_URL");
        if (!url.startsWith("jdbc:mysql://127.0.0.1:") || !url.contains("/llm_gateway?")) {
            throw new IllegalArgumentException("The demo must use its isolated local database");
        }
        try (var db = DriverManager.getConnection(url, "gateway", env("DB_PASSWORD"))) {
            db.setAutoCommit(false);
            if (args.length == 0) {
                long department = insert(db, "INSERT INTO departments(name,account_id) VALUES('演示登录',0)");
                long account = insert(db,"INSERT INTO quota_accounts(owner_type,owner_id) VALUES(1,?)",department);
                update(db,"UPDATE departments SET account_id=? WHERE id=?",account,department);
                var encoder = new BCryptPasswordEncoder();
                for (String name : new String[]{"admin", "lead", "staff"}) {
                    int role = name.equals("admin") ? 10 : name.equals("lead") ? 5 : 1;
                    long user = insert(db,"INSERT INTO users(username,password_hash,dept_id,role,account_id) VALUES(?,?,?,?,0)",
                            "m7-"+name,encoder.encode(env("M7_DEMO_PASSWORD")),department,role);
                    long person = insert(db,"INSERT INTO quota_accounts(owner_type,owner_id) VALUES(2,?)",user);
                    update(db,"UPDATE users SET account_id=? WHERE id=?",person,user);
                    if (role == 1) { System.out.println("M7_STAFF_ID="+user); }
                }
            } else {
                long department = Long.parseLong(args[0]);
                update(db,"UPDATE users SET dept_id=? WHERE username IN ('m7-lead','m7-staff')",department);
            }
            db.commit();
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) { throw new IllegalStateException("Missing " + name); }
        return value;
    }

    private static long insert(Connection db, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i=0; i<values.length; i++) { statement.setObject(i+1,values[i]); }
            statement.executeUpdate();
            try (var id = statement.getGeneratedKeys()) {
                if (!id.next()) { throw new IllegalStateException("No generated id"); }
                return id.getLong(1);
            }
        }
    }

    private static void update(Connection db, String sql, Object... values) throws Exception {
        try (var statement = db.prepareStatement(sql)) {
            for (int i=0; i<values.length; i++) { statement.setObject(i+1,values[i]); }
            statement.executeUpdate();
        }
    }
}
