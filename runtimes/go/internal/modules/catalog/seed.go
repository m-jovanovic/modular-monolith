package catalog

import (
	"context"
	"fmt"
	"log/slog"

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

// SeedDemoCatalog creates the demo categories and products when the catalog is empty. It stops at the first
// failure.
func (m *Module) SeedDemoCatalog(ctx context.Context) error {
	existing, err := m.getCategories.Handle(ctx, features.GetCategoriesQuery{})
	if err != nil || len(existing.Value()) > 0 {
		return err
	}
	slog.InfoContext(ctx, "seeding the demo catalog")
	for _, demo := range demoCatalog {
		category, err := m.createCategory.Handle(ctx, demo.category)
		if err != nil {
			return fmt.Errorf("seed demo category %s: %w", demo.category.Slug, err)
		}
		if category.IsFailure() {
			return fmt.Errorf("seed demo category %s: %w", demo.category.Slug, category.Error())
		}
		for _, product := range demo.products {
			product.CategoryID = category.Value()
			created, err := m.createProduct.Handle(ctx, product)
			if err != nil {
				return fmt.Errorf("seed demo product %s: %w", product.SKU, err)
			}
			if created.IsFailure() {
				return fmt.Errorf("seed demo product %s: %w", product.SKU, created.Error())
			}
		}
	}
	return nil
}
