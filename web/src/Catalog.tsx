import { memo, useState } from 'react';
import { Plus } from 'lucide-react';
import { api, type Product } from './api';
import {
  closeOnSuccess,
  ActionForm,
  Badge,
  field,
  Filter,
  Listing,
  LoadError,
  matches,
  Modal,
  money,
  ProductMark,
  SearchBox,
  Title,
  type ScreenProps
} from './ui';
import { latest, onePage, shown, typingPause, useList } from './workspace';

const ProductRow = memo(function ProductRow({
  product: p,
  open
}: {
  product: Product;
  open: (p: Product) => void;
}) {
  return (
    <tr>
      <td>
        <button className="product-cell" onClick={() => open(p)}>
          <ProductMark sku={p.sku} />
          <span>
            <strong>{p.name}</strong>
            <small className="mono">{p.sku}</small>
          </span>
        </button>
      </td>
      <td>{p.categoryName}</td>
      <td className="numeric">{money(p.unitPrice, p.currency)}</td>
      <td>
        <Badge status={p.status} />
      </td>
    </tr>
  );
});

export default function Catalog({ version, token, can, done }: ScreenProps) {
  const [active, setActive] = useState<Product | 'category' | 'new' | null>(null);
  const [query, setQuery] = useState('');
  const [status, setStatus] = useState('');
  const [categoryId, setCategoryId] = useState('');
  const categories = useList('categories', version, () => onePage(api.getCategories()));
  const categoryRows = categories.loaded?.rows ?? [];
  const names = new Map<string, number>();
  for (const c of categoryRows) names.set(c.name, (names.get(c.name) ?? 0) + 1);
  const options = categoryRows.map((c) => ({
    id: c.id,
    label: names.get(c.name) === 1 ? c.name : c.name + ' (' + c.slug + ')'
  }));
  const search = query.trim();
  const list = useList(
    'products',
    version,
    (page, signal) => api.getProducts({ search, status, categoryId, page }, signal),
    { key: JSON.stringify([search, status, categoryId]), delay: search ? typingPause : 0 }
  );
  const products = shown(
    list,
    (p) =>
      matches(query, p.name, p.sku) &&
      (!status || p.status === status) &&
      (!categoryId || p.categoryId === categoryId)
  );
  // The API searches names and SKUs. A term that names a category leads to its filter.
  const named = search
    ? options.filter((c) => c.id !== categoryId && matches(search, c.label)).slice(0, 5)
    : [];
  const selected = active && typeof active === 'object' ? latest(list, active) : null;
  const finish = closeOnSuccess(() => setActive(null), done);
  return (
    <>
      <Title
        title="Product catalog"
        description="Manage product specifications, pricing and publication."
      >
        {can('catalog:modify') && (
          <div className="buttons">
            <button className="secondary" onClick={() => setActive('category')}>
              New category
            </button>
            <button className="primary" onClick={() => setActive('new')}>
              <Plus size={16} />
              Product
            </button>
          </div>
        )}
      </Title>
      <LoadError lists={[categories]} />
      <section className="panel">
        <div className="toolbar">
          <SearchBox value={query} change={setQuery} label="Search the catalog" />
          <Filter
            label="All statuses"
            value={status}
            change={setStatus}
            options={['Active', 'Draft', 'Discontinued']}
          />
          <select aria-label="All categories" value={categoryId} onChange={(e) => setCategoryId(e.target.value)}>
            <option value="">All categories</option>
            {options.map((c) => (
              <option key={c.id} value={c.id}>{c.label}</option>
            ))}
          </select>
        </div>
        {named.length > 0 && (
          <div className="toolbar suggestions">
            Categories
            {named.map((c) => (
              <button
                key={c.id}
                className="secondary"
                onClick={() => {
                  setCategoryId(c.id);
                  setQuery('');
                }}
              >
                {c.label}
              </button>
            ))}
          </div>
        )}
        <Listing list={list} rows={products} empty="No products match this view.">
          <table>
            <thead>
              <tr>
                <th>Product / SKU</th>
                <th>Category</th>
                <th className="numeric">Unit price</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              {products.map((p) => (
                <ProductRow key={p.id} product={p} open={setActive} />
              ))}
            </tbody>
          </table>
        </Listing>
      </section>
      {active === 'category' && (
        <Modal title="New category" close={() => setActive(null)}>
          <ActionForm
            done={finish}
            submit="Create category"
            save={async (f) => {
              await api.createCategory(
                {
                  name: field(f, 'name'),
                  slug: field(f, 'slug'),
                  description: field(f, 'description')
                },
                token
              );
              return 'Category created.';
            }}
          >
            <label>
              Category name
              <input name="name" required />
            </label>
            <label>
              Slug
              <input
                name="slug"
                required
                pattern="[a-z0-9]+(-[a-z0-9]+)*"
                placeholder="industrial-edge"
              />
            </label>
            <label>
              Description
              <input name="description" required />
            </label>
          </ActionForm>
        </Modal>
      )}
      {active === 'new' && (
        <Modal title="New product" close={() => setActive(null)}>
          <ActionForm
            done={finish}
            submit="Create product"
            save={async (f) => {
              await api.createProduct(
                {
                  name: field(f, 'name'),
                  sku: field(f, 'sku'),
                  categoryId: field(f, 'categoryId'),
                  description: field(f, 'description'),
                  unitPrice: Number(f.get('price')),
                  currency: 'USD',
                  weightGrams: Number(f.get('weight')),
                  publishImmediately: f.has('publish')
                },
                token
              );
              return 'Product created.';
            }}
          >
            <label>
              Product name
              <input name="name" required />
            </label>
            <div className="form-pair">
              <label>
                SKU
                <input name="sku" required />
              </label>
              <label>
                Category
                <select name="categoryId" required>
                  {options.map((c) => (
                    <option key={c.id} value={c.id}>
                      {c.label}
                    </option>
                  ))}
                </select>
              </label>
            </div>
            <label>
              Description
              <textarea name="description" required />
            </label>
            <div className="form-pair">
              <label>
                Unit price (USD)
                <input name="price" type="number" step="0.01" min="0.01" required />
              </label>
              <label>
                Weight (g)
                <input name="weight" type="number" min="1" required />
              </label>
            </div>
            <small>
              Publishing adds the product to Inventory with no stock. The warehouse sets its opening count and reorder
              point there.
            </small>
            <label className="check">
              <input name="publish" type="checkbox" />
              Publish immediately
            </label>
          </ActionForm>
        </Modal>
      )}
      {selected && (
        <Modal title={selected.name} close={() => setActive(null)}>
          <div className="detail">
            <div className="record-id">
              {selected.sku}
              <Badge status={selected.status} />
            </div>
            <p>{selected.description}</p>
            <dl className="facts">
              <div>
                <dt>Unit price</dt>
                <dd>{money(selected.unitPrice, selected.currency)}</dd>
              </div>
              <div>
                <dt>Weight</dt>
                <dd>{selected.weightGrams} g</dd>
              </div>
            </dl>
            {can('catalog:modify') && selected.status !== 'Discontinued' && (
              <>
                <ActionForm
                  submit="Update price"
                  done={finish}
                  save={async (f) => {
                    await api.updateProductPrice(selected.id, Number(f.get('price')), token);
                    return 'Price updated.';
                  }}
                >
                  <label>
                    New unit price ({selected.currency})
                    <input name="price" type="number" min="0.01" step="0.01" required />
                  </label>
                </ActionForm>
                {selected.status === 'Draft' && (
                  <ActionForm
                    submit="Publish product"
                    done={finish}
                    save={async () => {
                      await api.publishProduct(selected.id, token);
                      return 'Product published.';
                    }}
                  />
                )}
                <details>
                  <summary>Discontinue product</summary>
                  <ActionForm
                    danger
                    submit="Confirm discontinuation"
                    done={finish}
                    save={async () => {
                      await api.discontinueProduct(selected.id, token);
                      return 'Product discontinued.';
                    }}
                  >
                    <p>New customer and supplier orders will no longer accept this product.</p>
                  </ActionForm>
                </details>
              </>
            )}
          </div>
        </Modal>
      )}
    </>
  );
}
