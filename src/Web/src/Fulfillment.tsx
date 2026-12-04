import { useState } from 'react';
import { Plus, Trash2 } from 'lucide-react';
import { api, type Order, type Shipment } from './api';
import { ActionForm, Badge, date, Empty, field, Filter, matches, Modal, money, RowLink, SearchBox, Title, type ScreenProps } from './ui';

function NewOrder({ data, token, done }: ScreenProps) {
  const [lines, setLines] = useState([0]);
  const products = data.products.filter(p => p.status === 'Active');
  return <ActionForm submit="Place order" done={done} save={async f => {
    const result = await api.placeOrder({ recipientName: field(f,'recipient'), shippingStreet: field(f,'street'), shippingCity: field(f,'city'), shippingCountry: field(f,'country'), shippingPostalCode: field(f,'postal'),
      items: lines.map(i => ({ productId: field(f,'product' + i), quantity: Number(f.get('qty' + i)) })) },token);
    return 'Order ' + result.orderId.slice(0, 8).toUpperCase() + ' submitted for stock confirmation.';
  }}><label>Recipient name<input name="recipient" required autoComplete="name" /></label><label>Street address<input name="street" required autoComplete="street-address" /></label>
    <div className="form-pair"><label>City<input name="city" required /></label><label>Postal code<input name="postal" required /></label></div><label>Country<input name="country" required /></label>
    <h3>Order lines</h3>{lines.map(i => <div className="order-line" key={i}><label>Product<select name={'product' + i} required defaultValue=""><option disabled value="">Select product</option>{products.map(p => <option key={p.id} value={p.id}>{p.sku} · {money(p.unitPrice,p.currency)}</option>)}</select></label><label>Quantity<input type="number" name={'qty' + i} min="1" defaultValue="1" required /></label>
    {lines.length > 1 && <button type="button" className="icon-button" aria-label="Remove line" onClick={() => setLines(lines.filter(id => id !== i))}><Trash2 size={16} /></button>}</div>)}
    <button type="button" className="secondary" onClick={() => setLines([...lines, Math.max(...lines) + 1])}><Plus size={14} />Add line</button></ActionForm>;
}

function OrderDetail({ order, ...props }: ScreenProps & { order: Order }) {
  return <div className="detail"><div className="record-id">{order.customerName}<Badge status={order.status} /></div>
    <p>{order.customerEmail}</p><address>{order.shippingStreet}<br />{order.shippingCity}, {order.shippingPostalCode} · {order.shippingCountry}</address>
    <ul className="activity">{order.items.map(item => <li key={item.id}><span><strong>{item.productName}</strong><small>{item.sku} · {item.quantity} × {money(item.unitPrice,order.currency)}</small></span><b>{money(item.lineTotal,order.currency)}</b></li>)}</ul>
    <div className="total"><span>Order total</span><strong>{money(order.totalAmount,order.currency)}</strong></div>
    {order.trackingCode && <p>{order.carrier} · {order.trackingCode}</p>}
    {(order.rejectionReason || order.cancellationReason) && <p className="context-note">{order.rejectionReason || order.cancellationReason}</p>}
    {props.can('orders:create') && ['Confirmed','PendingStock'].includes(order.status) && <details><summary>Cancel order</summary>
      <ActionForm submit="Confirm cancellation" danger done={props.done} save={async f => { await api.cancelOrder(order.id,field(f,'reason'),props.token); return order.orderNumber + ' cancelled.'; }}>
        <label>Cancellation reason<input name="reason" required maxLength={250} /></label></ActionForm></details>}
  </div>;
}

function ShipmentDetail({ shipment: s, token, can, done }: ScreenProps & { shipment: Shipment }) {
  const steps = { Pending: 'Start picking', Picking: 'Mark packed', Packed: 'Dispatch shipment', Dispatched: 'Confirm delivery', Cancelled: '', Delivered: '' };
  return <div className="detail"><div className="record-id">{s.orderNumber}<Badge status={s.status} /></div><h3>Ship to</h3><address><strong>{s.recipientName}</strong><br />{s.shippingStreet}<br />{s.shippingCity}, {s.shippingPostalCode} · {s.shippingCountry}</address>
    <ul className="activity">{s.items.map(item => <li key={item.id}><span><strong>{item.productName}</strong><small>{item.sku}</small></span><b>{item.quantity} units</b></li>)}</ul>
    {s.carrier && <p className="context-note">{s.carrier} · {s.trackingCode}</p>}
    {can('shipments:manage') && steps[s.status] && <ActionForm submit={steps[s.status]} done={done} save={async f => {
      switch (s.status) {
        case 'Pending': await api.startPicking(s.id,token); break;
        case 'Picking': await api.packShipment(s.id,token); break;
        case 'Packed': await api.dispatchShipment(s.id,field(f,'carrier'),field(f,'tracking'),token); break;
        case 'Dispatched': await api.deliverShipment(s.id,token); break;
      }
      return s.shipmentNumber + ' updated.';
    }}>{s.status === 'Packed' && <><label>Carrier<input name="carrier" required /></label><label>Tracking code (optional)<input name="tracking" /></label></>}</ActionForm>}
  </div>;
}

export default function Fulfillment({ shipping, ...props }: ScreenProps & { shipping: boolean }) {
  const [query, setQuery] = useState('');
  const [status, setStatus] = useState(props.filter);
  const [active, setActive] = useState('');
  const { data, can } = props;
  const orders = data.orders.filter(o => matches(query,o.orderNumber,o.customerName,o.customerEmail) && (!status || o.status === status));
  const shipments = data.shipments.filter(s => matches(query,s.orderNumber,s.shipmentNumber,s.recipientName) && (!status || s.status === status));
  const order = data.orders.find(o => o.id === active);
  const shipment = data.shipments.find(s => s.id === active);
  const finish = (message: string) => { setActive(''); props.done(message); };
  return <><Title title={shipping ? 'Shipments' : 'Sales orders'} description={shipping ? 'Pick, pack and dispatch orders, then confirm delivery.' : 'Track customer orders from stock reservation through delivery.'}>
    {!shipping && can('orders:create') && <button className="primary" onClick={() => setActive('new')}><Plus size={16} />Sales order</button>}</Title>
    <section className="panel"><div className="toolbar"><SearchBox label={shipping ? 'Search shipments' : 'Search sales orders'} value={query} change={setQuery} />
    <Filter label="All statuses" value={status} change={setStatus} options={shipping ? ['Pending','Picking','Packed','Dispatched','Delivered','Cancelled'] : ['PendingStock','Confirmed','Shipped','Delivered','StockRejected','Cancelled']} /></div>
    {(shipping ? shipments : orders).length ? <div className="scroll-table"><table><thead><tr><th>{shipping ? 'Shipment' : 'Sales order'}</th><th>{shipping ? 'Recipient' : 'Customer'}</th><th>{shipping ? 'Destination' : 'Total'}</th><th>Status</th></tr></thead><tbody>
      {shipping ? shipments.map(s => <tr key={s.id}><td><RowLink onClick={() => setActive(s.id)}>{s.shipmentNumber}</RowLink><small>{s.orderNumber}</small></td><td>{s.recipientName}</td><td>{s.shippingCity}, {s.shippingCountry}</td><td><Badge status={s.status} /></td></tr>)
      : orders.map(o => <tr key={o.id}><td><RowLink onClick={() => setActive(o.id)}>{o.orderNumber}</RowLink><small>{date(o.createdAtUtc)}</small></td><td>{o.customerName}</td><td>{money(o.totalAmount,o.currency)}</td><td><Badge status={o.status} /></td></tr>)}
    </tbody></table></div> : <Empty>{shipping ? 'No shipments match this view.' : 'No sales orders match this view.'}</Empty>}</section>
    {active === 'new' && <Modal title="New sales order" close={() => setActive('')}><NewOrder {...props} done={finish} /></Modal>}
    {order && <Modal title={order.orderNumber} close={() => setActive('')}><OrderDetail {...props} order={order} done={finish} /></Modal>}
    {shipment && <Modal title={shipment.shipmentNumber} close={() => setActive('')}><ShipmentDetail {...props} shipment={shipment} done={finish} /></Modal>}
  </>;
}
