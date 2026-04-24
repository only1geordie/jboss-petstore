package com.acme.petshop.rest;

import com.acme.petshop.ejb.OrderService;
import com.acme.petshop.entity.OrderLine;

import javax.ejb.EJB;
import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.List;

@Path("/orders")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class OrderResource {

    @EJB
    private OrderService orderService;

    @POST
    public Response place(List<OrderLine> items) {
        if (items == null || items.isEmpty()) {
            return Response.status(Response.Status.BAD_REQUEST).entity("items required").build();
        }
        long total = orderService.placeOrder(items);
        return Response.ok("{\"total_items\":" + total + "}").build();
    }
}
