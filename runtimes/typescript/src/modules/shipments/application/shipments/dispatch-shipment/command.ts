export interface DispatchShipmentCommand {
  readonly shipmentId: string;
  readonly carrier: string;
  readonly trackingCode?: string | null;
}
