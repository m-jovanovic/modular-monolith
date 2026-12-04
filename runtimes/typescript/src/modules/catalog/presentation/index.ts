import { Hono } from "hono";
import type { CommandHandler, PagedList, QueryHandler } from "../../../common/application/index.js";
import type { OrbitHttpEnv } from "../../../common/presentation/index.js";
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
import {
  registerCreateCategoryEndpoint,
  registerGetCategoriesEndpoint,
} from "./categories/index.js";
import {
  registerCreateProductEndpoint,
  registerDiscontinueProductEndpoint,
  registerGetProductByIdEndpoint,
  registerPublishProductEndpoint,
  registerSearchProductsEndpoint,
  registerUpdateProductDetailsEndpoint,
  registerUpdateProductPriceEndpoint,
} from "./products/index.js";

export * from "./permissions.js";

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

  registerGetCategoriesEndpoint(router, deps);
  registerCreateCategoryEndpoint(router, deps);
  registerSearchProductsEndpoint(router, deps);
  registerGetProductByIdEndpoint(router, deps);
  registerCreateProductEndpoint(router, deps);
  registerPublishProductEndpoint(router, deps);
  registerUpdateProductDetailsEndpoint(router, deps);
  registerUpdateProductPriceEndpoint(router, deps);
  registerDiscontinueProductEndpoint(router, deps);

  return router;
}
