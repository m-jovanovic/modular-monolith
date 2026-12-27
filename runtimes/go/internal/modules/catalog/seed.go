package catalog

import (
	"context"
	"fmt"
	"slices"

	"github.com/google/uuid"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/common/domain"
	"github.com/m-jovanovic/modular-monolith/runtimes/go/internal/modules/catalog/features"
)

type demoCategory struct {
	category features.CreateCategoryCommand
	products []features.CreateProductCommand
}

var demoCatalog = []demoCategory{
	{
		category: features.CreateCategoryCommand{
			Slug:        "compute-nodes",
			Name:        "Compute & Rack Nodes",
			Description: "High-density rack servers and AI inference blade units.",
		},
		products: []features.CreateProductCommand{
			{
				SKU:                "SRV-BLADE-X2",
				Name:               "Rackmount Blade Server X2 (64-Core)",
				Description:        "Dual-socket 2U rackmount compute node with redundant NVMe bays.",
				UnitPrice:          domain.MustMoney("4250.00"),
				Currency:           "USD",
				WeightGrams:        14800,
				PublishImmediately: true,
			},
			{
				SKU:                "GPU-MOD-H200",
				Name:               "Tensor Accelerator Module 141GB",
				Description:        "High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.",
				UnitPrice:          domain.MustMoney("8900.00"),
				Currency:           "USD",
				WeightGrams:        3200,
				PublishImmediately: true,
			},
		},
	},
	{
		category: features.CreateCategoryCommand{
			Slug:        "optical-networking",
			Name:        "Optical Networking",
			Description: "Top-of-rack switches, transceivers, and low-latency interconnects.",
		},
		products: []features.CreateProductCommand{
			{
				SKU:                "SW-TOR-400G",
				Name:               "32-Port 400GbE Top-of-Rack Switch",
				Description:        "Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
				UnitPrice:          domain.MustMoney("6100.00"),
				Currency:           "USD",
				WeightGrams:        9400,
				PublishImmediately: true,
			},
			{
				SKU:                "OPT-QSFP-DD",
				Name:               "400G QSFP-DD Optical Transceiver",
				Description:        "Single-mode 2km optical transceiver module for data center fabrics.",
				UnitPrice:          domain.MustMoney("390.00"),
				Currency:           "USD",
				WeightGrams:        180,
				PublishImmediately: true,
			},
		},
	},
	{
		category: features.CreateCategoryCommand{
			Slug:        "industrial-edge",
			Name:        "Industrial Edge Gateways",
			Description: "Ruggedized telemetry gateways and DIN-rail sensor controllers.",
		},
		products: []features.CreateProductCommand{
			{
				SKU:                "EDG-GW-PRO",
				Name:               "Rugged Industrial Telemetry Gateway",
				Description:        "IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
				UnitPrice:          domain.MustMoney("1150.00"),
				Currency:           "USD",
				WeightGrams:        2100,
				PublishImmediately: true,
			},
			{
				SKU:         "EDG-NPU-MINI",
				Name:        "Compact Vision Edge Unit (Draft)",
				Description: "Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
				UnitPrice:   domain.MustMoney("780.00"),
				Currency:    "USD",
				WeightGrams: 950,
			},
		},
	},
}

// SeedDemoCatalog resumes an interrupted seed without replacing an existing product or category.
func (m *Module) SeedDemoCatalog(ctx context.Context) error {
	existing, err := m.getCategories.Handle(ctx, features.GetCategoriesQuery{})
	if err != nil {
		return err
	}
	// A partial seed contains exactly the first N demo categories, possibly renamed.
	categories := existing.Value()
	if len(categories) > len(demoCatalog) {
		return nil
	}
	prefix := demoCatalog[:len(categories)]
	for _, category := range categories {
		if !slices.ContainsFunc(prefix, func(demo demoCategory) bool {
			return category.Slug == demo.category.Slug
		}) {
			return nil
		}
	}

	if len(prefix) > 0 {
		var demoSKUs []string
		for _, demo := range prefix {
			for _, product := range demo.products {
				demoSKUs = append(demoSKUs, product.SKU)
			}
		}
		var hasCustom bool
		if err := m.pool.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM catalog.products WHERE sku <> ALL ($1))", demoSKUs).Scan(&hasCustom); err != nil {
			return err
		}
		if hasCustom {
			return nil
		}
	}

	for _, demo := range demoCatalog {
		id, err := m.ensureDemoCategory(ctx, demo.category)
		if err != nil {
			return fmt.Errorf("seed demo category %s: %w", demo.category.Slug, err)
		}
		for _, product := range demo.products {
			product.CategoryID = id
			created, err := m.createProduct.Handle(ctx, product)
			if err != nil {
				return fmt.Errorf("seed demo product %s: %w", product.SKU, err)
			}
			if created.IsFailure() && created.Error().Code != "Catalog.DuplicateSku" {
				return fmt.Errorf("seed demo product %s: %w", product.SKU, created.Error())
			}
		}
	}
	return nil
}

func (m *Module) ensureDemoCategory(ctx context.Context, cmd features.CreateCategoryCommand) (uuid.UUID, error) {
	created, err := m.createCategory.Handle(ctx, cmd)
	if err != nil {
		return uuid.Nil, err
	}
	if created.IsSuccess() {
		return created.Value(), nil
	}
	if created.Error().Code != "Catalog.CategorySlugExists" {
		return uuid.Nil, created.Error()
	}

	// The previous run or another instance created the category.
	existing, err := m.getCategories.Handle(ctx, features.GetCategoriesQuery{})
	if err != nil {
		return uuid.Nil, err
	}
	for _, category := range existing.Value() {
		if category.Slug == cmd.Slug {
			return uuid.Parse(category.ID)
		}
	}
	return uuid.Nil, created.Error()
}
