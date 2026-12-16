import { Router, type Request } from 'express';
import { z } from 'zod';
import type { Config } from '../config';
import type { CatalogClient } from '../catalogClient';
import { orderCancelled, orderCreated, TOPICS, type EventPublisher } from '../events';
import { forbidden, HttpError, notFound } from '../lib/errors';
import { log } from '../lib/logger';
import type { Order, OrderRepository } from '../orderRepository';
import { buildOrderLines, createOrderSchema, fetchProducts, idempotencyKeySchema, listOrdersQuerySchema } from '../orderService';

interface Deps {
  orders: OrderRepository;
  catalog: CatalogClient;
  publisher: EventPublisher;
  config: Pick<Config, 'usersApiUrl' | 'catalogApiUrl' | 'catalogTimeoutMs'>;
}

export function ordersRouter({ orders, catalog, publisher, config }: Deps): Router {
  const router = Router();

  async function loadOwnOrder(id: string, user: Express.Request['user']): Promise<Order> {
    const order = await orders.findById(id);
    if (!order) throw notFound('Order not found');
    if (user!.role !== 'admin' && order.userId !== user!.id) throw forbidden();
    return order;
  }

  // Successful requests have already passed the Orders authentication middleware.
  // Send the caller's token only to the configured Users and Catalog services.
  function options(req: Request): RequestInit {
    const headers: Record<string, string> = { accept: 'application/json' };
    const authorization = req.header('authorization');
    const requestId = req.header('x-request-id');
    if (authorization) headers.authorization = authorization;
    if (requestId) headers['x-request-id'] = requestId;
    return { headers, signal: AbortSignal.timeout(config.catalogTimeoutMs), redirect: 'error' };
  }

  async function read<T>(request: Promise<Response>, service: string): Promise<T> {
    try {
      const response = await request;
      if (!response.ok) throw new Error('Upstream returned an unsuccessful response');
      return (await response.json()) as T;
    } catch {
      throw new HttpError(503, 'DEPENDENCY_UNAVAILABLE', `The ${service} service could not supply checkout data`);
    }
  }

  router.post('/fulfillment-preview', async (req, res) => {
    const body = z.object({
      items: z.array(z.object({
        productId: z.string().regex(/^[a-f0-9]{24}$/i),
        quantity: z.number().int().min(1).max(100),
      }).strict()).min(1).max(20),
    }).strict().parse(req.body);
    const channel = z.enum(['web', 'mobile']).parse(req.header('x-shoplite-channel') ?? 'web');
    const quantities = new Map<string, number>();
    for (const { productId, quantity } of body.items) {
      const key = productId.toLowerCase();
      quantities.set(key, (quantities.get(key) ?? 0) + quantity);
    }
    const productIds = [...quantities.keys()];
    const catalogHeaders = new Headers(options(req).headers);
    catalogHeaders.delete('authorization');
    catalogHeaders.set('content-type', 'application/json');
    catalogHeaders.set('x-shoplite-channel', channel);
    const [customer, preferences, availability] = await Promise.all([
      read<{ name: string }>(fetch(`${config.usersApiUrl}/users/me`, options(req)), 'Users'),
      read<{ channels: ('email' | 'sms')[] }>(
        fetch(`${config.usersApiUrl}/users/me/delivery-preferences`, options(req)), 'Users'),
      read<{ items: Array<{ productId: string; name: string | null; stock: number | null; unitPriceCents: number | null }> }>(
        fetch(`${config.catalogApiUrl}/products/availability`, {
          ...options(req), method: 'POST', headers: catalogHeaders, body: JSON.stringify({ productIds }),
        }), 'Catalog'),
    ]);
    const items = productIds.map((productId) => {
      const entry = availability.items.find((item) => item.productId === productId);
      const requested = quantities.get(productId)!;
      const available = entry?.stock ?? null;
      return {
        productId, requested, available, name: entry?.name ?? null, unitPriceCents: entry?.unitPriceCents ?? null,
        status: available === null ? 'missing' : available < requested ? 'shortfall' : 'ready',
      };
    });
    res.set('x-shoplite-channel', channel).json({
      customerName: customer.name, notificationChannels: preferences.channels, items,
      canFulfill: items.every((item) => item.status === 'ready'),
    });
  });

  // A read-only preflight. A later order still re-prices items and does not reserve stock here.
  router.post('/quote', async (req, res) => {
    const body = createOrderSchema.parse(req.body);
    const customer = await read<{ name: string }>(fetch(`${config.usersApiUrl}/users/me`, options(req)), 'Users');
    const products = await fetchProducts(catalog, body.items.map((item) => item.productId), req.header('x-request-id'));
    const lines = buildOrderLines(body.items, products).map((line) => ({ ...line, lineTotalCents: line.quantity * line.unitPriceCents }));
    res.json({ customerName: customer.name, items: lines, totalCents: lines.reduce((sum, item) => sum + item.lineTotalCents, 0) });
  });

  // Order history is authoritative even when the live catalog has changed.
  // Return current stock only for the selected item to bound downstream calls.
  router.get('/:id/context', async (req, res) => {
    const order = await loadOwnOrder(req.params.id, req.user);
    const productId = typeof req.query.productId === 'string' ? req.query.productId : order.items[0]?.productId;
    if (!productId || !order.items.some((item) => item.productId === productId)) throw notFound('Item not found in this order');
    const [customer, stock, activity] = await Promise.all([
      read<{ name: string }>(fetch(`${config.usersApiUrl}/users/${encodeURIComponent(order.userId)}`, options(req)), 'Users'),
      read<{ productId: string; stock: number }>(fetch(`${config.catalogApiUrl}/products/${encodeURIComponent(productId)}/stock`, { signal: AbortSignal.timeout(config.catalogTimeoutMs), redirect: 'error' }), 'Catalog'),
      read<{ items: Array<{ id: string; type: string; message: string; createdAt: string }> }>(
        fetch(`${config.catalogApiUrl}/activity?orderId=${encodeURIComponent(order.id)}`, options(req)), 'Catalog'),
    ]);
    res.json({ order, customerName: customer.name, stock: { productId: stock.productId, stock: stock.stock }, activity: activity.items });
  });

  router.post('/', async (req, res) => {
    const body = createOrderSchema.parse(req.body);
    const rawKey = req.header('Idempotency-Key');
    const idempotencyKey = rawKey === undefined ? undefined : idempotencyKeySchema.parse(rawKey);
    const requestId = req.header('x-request-id');
    const userId = req.user!.id;

    if (idempotencyKey) {
      const existing = await orders.findByIdempotencyKey(userId, idempotencyKey);
      if (existing) {
        res.status(200).setHeader('Idempotent-Replayed', 'true').json(existing);
        return;
      }
    }

    const products = await fetchProducts(catalog, body.items.map((i) => i.productId), requestId);
    const lines = buildOrderLines(body.items, products);
    const { order, created } = await orders.create({ userId, idempotencyKey, lines });
    if (!created) {
      res.status(200).setHeader('Idempotent-Replayed', 'true').json(order);
      return;
    }

    try {
      await publisher.publish(TOPICS.orderCreated, order.id, orderCreated(order), requestId ? { 'x-request-id': requestId } : {});
    } catch (err) {
      log.error('failed to publish order.created', { orderId: order.id, err: String(err) });
      await orders.markFailed(order.id, 'EVENT_PUBLISH_FAILED');
      throw new HttpError(503, 'EVENTS_UNAVAILABLE', 'The order could not be queued for processing, please retry', {
        orderId: order.id,
      });
    }

    res.status(201).location(`/orders/${order.id}`).json(order);
  });

  router.get('/', async (req, res) => {
    const q = listOrdersQuerySchema.parse(req.query);
    const isAdmin = req.user!.role === 'admin';
    // Customers always see only their own orders; admins can filter by userId.
    const userId = isAdmin ? q.userId : req.user!.id;
    const { items, total } = await orders.list({ userId, status: q.status, page: q.page, limit: q.limit });
    res.json({ items, total, page: q.page, limit: q.limit });
  });

  router.get('/:id', async (req, res) => {
    res.json(await loadOwnOrder(req.params.id, req.user));
  });

  router.post('/:id/cancel', async (req, res) => {
    const current = await loadOwnOrder(req.params.id, req.user);
    const result = await orders.cancel(current.id);
    if (!result) {
      const latest = (await orders.findById(current.id))!;
      throw new HttpError(409, 'INVALID_STATUS', `An order that is ${latest.status} cannot be cancelled`, {
        status: latest.status,
      });
    }
    const requestId = req.header('x-request-id');
    try {
      await publisher.publish(
        TOPICS.orderCancelled,
        result.order.id,
        orderCancelled(result.order, result.previousStatus),
        requestId ? { 'x-request-id': requestId } : {},
      );
    } catch (err) {
      // The cancellation stands; stock release will be missing, so make it loud.
      log.error('failed to publish order.cancelled', { orderId: result.order.id, err: String(err) });
    }
    res.json(result.order);
  });

  return router;
}
