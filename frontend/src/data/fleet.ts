export type VehicleStatus = "In transit" | "Idle" | "Attention" | "Service";
export type Vehicle = {
  id: string;
  name: string;
  type: string;
  driver: string;
  status: VehicleStatus;
  route: string;
  eta: string;
  utilization: number;
  fuel: number;
  service: string;
  x: number;
  y: number;
  routeId: string;
};
export const vehicles: Vehicle[] = [
  {
    id: "FP-2847",
    name: "Atlas 2847",
    type: "Volvo FH16",
    driver: "Thabo Mokoena",
    status: "In transit",
    route: "Johannesburg → Durban",
    eta: "14:25",
    utilization: 82,
    fuel: 68,
    service: "12 days",
    x: 63,
    y: 66,
    routeId: "city-deep-durban",
  },
  {
    id: "FP-1082",
    name: "Kalahari 1082",
    type: "Scania R500",
    driver: "Lerato Khumalo",
    status: "In transit",
    route: "Pretoria → Polokwane",
    eta: "11:40",
    utilization: 76,
    fuel: 51,
    service: "28 days",
    x: 49,
    y: 32,
    routeId: "pretoria-polokwane",
  },
  {
    id: "FP-3391",
    name: "Highveld 3391",
    type: "MAN TGX",
    driver: "Sipho Dlamini",
    status: "Attention",
    route: "Durban regional loop",
    eta: "Delayed 36m",
    utilization: 64,
    fuel: 18,
    service: "Overdue",
    x: 29,
    y: 72,
    routeId: "durban-regional-loop",
  },
  {
    id: "FP-2256",
    name: "Karoo 2256",
    type: "Mercedes Actros",
    driver: "Naledi Sekete",
    status: "Idle",
    route: "Johannesburg → Pretoria",
    eta: "—",
    utilization: 12,
    fuel: 91,
    service: "7 days",
    x: 17,
    y: 82,
    routeId: "johannesburg-pretoria",
  },
  {
    id: "FP-4910",
    name: "Drakensberg 4910",
    type: "Volvo FMX",
    driver: "David Naidoo",
    status: "Service",
    route: "Durban workshop",
    eta: "Tomorrow",
    utilization: 0,
    fuel: 44,
    service: "In service",
    x: 79,
    y: 74,
    routeId: "durban-regional-loop",
  },
  {
    id: "FP-1754",
    name: "Limpopo 1754",
    type: "Isuzu FXZ",
    driver: "Kagiso Molefe",
    status: "In transit",
    route: "Pretoria → Mbombela",
    eta: "16:05",
    utilization: 71,
    fuel: 62,
    service: "19 days",
    x: 70,
    y: 39,
    routeId: "pretoria-mbombela",
  },
];
export const alerts = [
  {
    level: "critical",
    title: "Fuel exposure projected",
    meta: "FP-3391 · 2 min ago · 54 km range",
    vehicleId: "FP-3391",
    score: "High",
  },
  {
    level: "warn",
    title: "Geofence dwell exceeded",
    meta: "FP-1082 · 18 min ago · +12 min",
    vehicleId: "FP-1082",
    score: "Med",
  },
  {
    level: "info",
    title: "Route milestone completed",
    meta: "FP-2847 · 27 min ago · on plan",
    vehicleId: "FP-2847",
    score: "Info",
  },
];
