import type { SchemaTransactionContext } from "../../../../common/infrastructure/index.js";
import { Customer, type CustomerRepository } from "../../domain/index.js";

export class PgCustomerRepository implements CustomerRepository {
  private readonly tx: SchemaTransactionContext;

  public constructor(tx: SchemaTransactionContext) {
    this.tx = tx;
  }

  public async getById(id: string): Promise<Customer | null> {
    const res = await this.tx.client.query<{
      id: string;
      email: string;
      first_name: string;
      last_name: string;
      created_at_utc: Date | string;
    }>(
      `SELECT id, email, first_name, last_name, created_at_utc
       FROM orders.customers
       WHERE id = $1::uuid`,
      [id],
    );
    const row = res.rows[0];
    if (!row) {
      return null;
    }
    return Customer.rehydrate({
      id: row.id,
      email: row.email,
      firstName: row.first_name,
      lastName: row.last_name,
      createdAtUtc: new Date(row.created_at_utc),
    });
  }

  public async insert(customer: Customer): Promise<void> {
    await this.tx.client.query(
      `INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
       VALUES ($1, $2, $3, $4, $5)
       ON CONFLICT (id) DO NOTHING`,
      [customer.id, customer.email, customer.firstName, customer.lastName, customer.createdAtUtc],
    );
  }

  public async update(customer: Customer): Promise<void> {
    await this.tx.client.query(
      `UPDATE orders.customers
       SET email = $2,
           first_name = $3,
           last_name = $4
       WHERE id = $1::uuid`,
      [customer.id, customer.email, customer.firstName, customer.lastName],
    );
  }
}
