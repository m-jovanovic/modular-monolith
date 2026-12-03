import { Hono } from "hono";
import {
  type CommandHandler,
  type PagedList,
  type QueryHandler,
  isValidUuid,
} from "../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../common/presentation/index.js";
import type {
  CategoryResponse,
  CreateCategoryCommand,
  CreateProductCommand,
  DiscontinueProductCommand,
  GetCategoriesQuery,
  GetProductByIdQuery,
  ProductResponse,
  PublishProductCommand,
  SearchProductsQuery,
  UpdateProductDetailsCommand,
  UpdateProductPriceCommand,
} from "../application/index.js";

export interface CatalogEndpointsDeps {
  readonly getCategoriesHandler: QueryHandler<GetCategoriesQuery, readonly CategoryResponse[]>;
  readonly createCategoryHandler: CommandHandler<CreateCategoryCommand, string>;
  readonly searchProductsHandler: QueryHandler<SearchProductsQuery, PagedList<ProductResponse>>;
  readonly getProductByIdHandler: QueryHandler<GetProductByIdQuery, ProductResponse>;
  readonly createProductHandler: CommandHandler<CreateProductCommand, string>;
  readonly publishProductHandler: CommandHandler<PublishProductCommand, void>;
  readonly updateProductDetailsHandler: CommandHandler<UpdateProductDetailsCommand, void>;
  readonly updateProductPriceHandler: CommandHandler<UpdateProductPriceCommand, void>;
  readonly discontinueProductHandler: CommandHandler<DiscontinueProductCommand, void>;
}

export function createCatalogRouter(deps: CatalogEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  router.get("/api/catalog/categories", async (c) => {
    const result = await deps.getCategoriesHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.post("/api/catalog/categories", requirePermission("catalog:modify"), async (c) => {
    const bodyResult = await parseJsonBody<{
      slug?: string;
      name?: string;
      description?: string | null;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.createCategoryHandler.handle({
      slug: bodyResult.value.slug ?? "",
      name: bodyResult.value.name ?? "",
      description: bodyResult.value.description ?? "",
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ categoryId: result.value }, 201, {
      Location: `/api/catalog/categories/${result.value}`,
    });
  });

  router.get("/api/catalog/products", async (c) => {
    const search = c.req.query("search") ?? null;
    const categoryId = c.req.query("categoryId") ?? null;
    const status = c.req.query("status") ?? null;
    const pageRaw = c.req.query("page");
    const pageSizeRaw = c.req.query("pageSize");

    const page = pageRaw ? Number.parseInt(pageRaw, 10) : 1;
    const pageSize = pageSizeRaw ? Number.parseInt(pageSizeRaw, 10) : 25;

    const result = await deps.searchProductsHandler.handle({
      searchTerm: search,
      categoryId,
      status,
      page: Number.isFinite(page) ? page : 1,
      pageSize: Number.isFinite(pageSize) ? pageSize : 25,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.get("/api/catalog/products/:id", async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const result = await deps.getProductByIdHandler.handle({ productId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.post("/api/catalog/products", requirePermission("catalog:modify"), async (c) => {
    const bodyResult = await parseJsonBody<{
      categoryId?: string;
      sku?: string;
      name?: string;
      description?: string | null;
      unitPrice?: number;
      currency?: string | null;
      weightGrams?: number;
      initialStockQuantity?: number;
      reorderThreshold?: number;
      publishImmediately?: boolean;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const b = bodyResult.value;
    const result = await deps.createProductHandler.handle({
      categoryId: b.categoryId ?? "",
      sku: b.sku ?? "",
      name: b.name ?? "",
      description: b.description ?? "",
      unitPrice: typeof b.unitPrice === "number" ? b.unitPrice : Number(b.unitPrice),
      currency: b.currency ?? "USD",
      weightGrams: typeof b.weightGrams === "number" ? b.weightGrams : Number(b.weightGrams),
      initialStockQuantity:
        b.initialStockQuantity === undefined ? 0 : Number(b.initialStockQuantity),
      reorderThreshold: b.reorderThreshold === undefined ? 5 : Number(b.reorderThreshold),
      publishImmediately: b.publishImmediately ?? true,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ productId: result.value }, 201, {
      Location: `/api/catalog/products/${result.value}`,
    });
  });

  router.post("/api/catalog/products/:id/publish", requirePermission("catalog:modify"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const result = await deps.publishProductHandler.handle({ productId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  router.put("/api/catalog/products/:id", requirePermission("catalog:modify"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const bodyResult = await parseJsonBody<{
      name?: string;
      description?: string | null;
      weightGrams?: number;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.updateProductDetailsHandler.handle({
      productId: id,
      name: bodyResult.value.name ?? "",
      description: bodyResult.value.description ?? "",
      weightGrams:
        typeof bodyResult.value.weightGrams === "number"
          ? bodyResult.value.weightGrams
          : Number(bodyResult.value.weightGrams),
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  router.put("/api/catalog/products/:id/price", requirePermission("catalog:modify"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const bodyResult = await parseJsonBody<{ unitPrice?: number }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.updateProductPriceHandler.handle({
      productId: id,
      unitPrice:
        typeof bodyResult.value.unitPrice === "number"
          ? bodyResult.value.unitPrice
          : Number(bodyResult.value.unitPrice),
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  router.post(
    "/api/catalog/products/:id/discontinue",
    requirePermission("catalog:modify"),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const result = await deps.discontinueProductHandler.handle({ productId: id });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );

  return router;
}
