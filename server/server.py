#!/usr/bin/env python3
"""Entrypoint compatible con Termux/supervisor.

La implementación vive en el paquete redmi_drive, separada en capas.
"""
from redmi_drive.app import main

if __name__ == "__main__":
    main()
