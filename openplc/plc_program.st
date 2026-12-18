(* Variable declaration (top area of "main", Structured Text) *)
VAR
  id : INT AT %QW0;
  voltage : INT AT %QW1;
  current : INT AT %QW2;
  power : INT AT %QW3;
  frequency : INT AT %QW4;
  status : INT AT %QW5;
  tick : INT := 0;
END_VAR

(* Program body - PLC1 *)
tick := tick + 1;
IF tick > 1000 THEN tick := 0; END_IF;
id := 1;
voltage := 115 + (tick MOD 11);
current := 10 + (tick MOD 5);
power := voltage * current / 10;
frequency := 59 + (tick MOD 3);
status := 1;

(* Program body - PLC2 *)
(*
tick := tick + 1;
IF tick > 1000 THEN tick := 0; END_IF;
id := 2;
voltage := 220 + (tick MOD 7);
current := 5 + (tick MOD 4);
power := voltage * current / 10;
frequency := 49 + (tick MOD 3);
status := 1;
*)

(* Modbus server: Modbus/TCP, All interfaces, port 502, Buffer Mapping %QW = 6 *)
